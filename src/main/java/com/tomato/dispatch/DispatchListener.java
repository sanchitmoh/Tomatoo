package com.tomato.dispatch;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs 4 virtual-thread dispatch workers woken by a dedicated Postgres LISTEN dispatch connection
 * (outside the Hikari pool) with a 500 ms polling fallback.
 */
@Component
@ConditionalOnProperty(name = "tomato.dispatch.schedulers-enabled", havingValue = "true", matchIfMissing = true)
public class DispatchListener {

    private static final Logger log = LoggerFactory.getLogger(DispatchListener.class);
    private static final int WORKER_COUNT = 4;

    private final DispatchWorker worker;
    private final String jdbcUrl;
    private final String username;
    private final String password;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Semaphore wakeSignal = new Semaphore(0);
    private ExecutorService executor;

    public DispatchListener(DispatchWorker worker,
                            @Value("${spring.datasource.url}") String jdbcUrl,
                            @Value("${spring.datasource.username}") String username,
                            @Value("${spring.datasource.password}") String password) {
        this.worker = worker;
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
    }

    @PostConstruct
    void start() {
        running.set(true);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        executor.submit(this::listenLoop);
        for (int i = 0; i < WORKER_COUNT; i++) {
            executor.submit(this::workerLoop);
        }
    }

    @PreDestroy
    void stop() {
        running.set(false);
        wakeSignal.release(WORKER_COUNT + 1);
        if (executor != null) {
            executor.shutdownNow();
        }
    }

    private void workerLoop() {
        while (running.get()) {
            try {
                while (running.get() && worker.runOnce()) {
                    // Drain available ready jobs immediately
                }
                wakeSignal.tryAcquire(500, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ex) {
                log.warn("Dispatch worker error: {}", ex.getMessage());
            }
        }
    }

    private void listenLoop() {
        while (running.get()) {
            try (Connection conn = DriverManager.getConnection(jdbcUrl, username, password);
                 Statement stmt = conn.createStatement()) {
                stmt.execute("LISTEN dispatch");
                PGConnection pgConn = conn.unwrap(PGConnection.class);
                while (running.get()) {
                    PGNotification[] notes = pgConn.getNotifications(500);
                    if (notes != null && notes.length > 0) {
                        wakeSignal.release(WORKER_COUNT);
                    }
                }
            } catch (Exception ex) {
                if (running.get()) {
                    log.warn("LISTEN dispatch connection lost, reconnecting: {}", ex.getMessage());
                    try {
                        Thread.sleep(1_000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
    }
}
