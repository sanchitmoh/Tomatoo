package com.tomato.tracking;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Manages orderId → Set<StreamSlot> with bounded queue (size 8, drop-oldest),
 * one virtual thread per stream, and 15s heartbeat.
 */
@Service
public class SseRegistry {

    private static final Logger log = LoggerFactory.getLogger(SseRegistry.class);
    private static final int QUEUE_CAPACITY = 8;
    private static final long HEARTBEAT_INTERVAL_MS = 15_000;
    private static final int RANDOMIZED_RETRY_MIN_SECONDS = 3;
    private static final int RANDOMIZED_RETRY_MAX_SECONDS = 10;

    private final ConcurrentHashMap<UUID, Set<StreamSlot>> streams = new ConcurrentHashMap<>();
    private final ObjectMapper objectMapper;
    private final ScheduledExecutorService heartbeatExecutor;
    private final AtomicInteger connectionCount = new AtomicInteger(0);
    private final Random random = new Random();

    public SseRegistry(ObjectMapper objectMapper, MeterRegistry meterRegistry) {
        this.objectMapper = objectMapper;
        this.heartbeatExecutor = Executors.newScheduledThreadPool(1, r -> {
            Thread t = new Thread(r, "sse-heartbeat");
            t.setDaemon(true);
            return t;
        });
        Gauge.builder("sse_connections", connectionCount, AtomicInteger::get)
                .description("Number of active SSE connections")
                .register(meterRegistry);
    }

    /**
     * Register a new SSE stream for an order.
     * Returns an SseEmitter that sends randomized retry hint on connect.
     */
    public SseEmitter register(UUID orderId, TrackEvent snapshot) {
        SseEmitter emitter = new SseEmitter(0L); // No timeout, managed manually
        ArrayBlockingQueue<TrackEvent> queue = new ArrayBlockingQueue<>(QUEUE_CAPACITY);
        StreamSlot slot = new StreamSlot(emitter, queue);

        streams.computeIfAbsent(orderId, k -> ConcurrentHashMap.newKeySet()).add(slot);
        connectionCount.incrementAndGet();

        // Schedule heartbeat
        ScheduledFuture<?> heartbeat = heartbeatExecutor.scheduleAtFixedRate(
                () -> sendHeartbeat(orderId, slot),
                HEARTBEAT_INTERVAL_MS,
                HEARTBEAT_INTERVAL_MS,
                TimeUnit.MILLISECONDS
        );
        slot.heartbeat = heartbeat;

        // Start draining thread
        Thread.ofVirtual().name("sse-" + orderId + "-" + System.nanoTime()).start(() -> drain(orderId, slot));

        emitter.onCompletion(() -> closeSlot(orderId, slot));
        emitter.onTimeout(() -> closeSlot(orderId, slot));
        emitter.onError(ex -> closeSlot(orderId, slot));

        // Send snapshot with randomized retry hint
        try {
            int retrySeconds = RANDOMIZED_RETRY_MIN_SECONDS + random.nextInt(RANDOMIZED_RETRY_MAX_SECONDS - RANDOMIZED_RETRY_MIN_SECONDS + 1);
            emitter.send(SseEmitter.event().reconnectTime(retrySeconds * 1000L).data(snapshot));
        } catch (IOException | IllegalStateException e) {
            log.warn("Failed to send snapshot for order {}: {}", orderId, e.getMessage());
            closeSlot(orderId, slot);
            try {
                emitter.completeWithError(e);
            } catch (Exception ignored) {
                // Already completed
            }
        }

        return emitter;
    }

    /**
     * Dispatch an event to all streams for an order (called by TrackListenerConfig).
     * Never blocks; drops oldest event if queue full.
     */
    public void dispatch(UUID orderId, TrackEvent event) {
        Set<StreamSlot> orderStreams = streams.get(orderId);
        if (orderStreams == null || orderStreams.isEmpty()) {
            return;
        }

        for (StreamSlot slot : orderStreams) {
            if (!slot.queue.offer(event)) {
                // Queue full; drop oldest and retry
                slot.queue.poll();
                slot.queue.offer(event);
            }
        }

        // Close streams on terminal status
        if ("DELIVERED".equals(event.status()) || "CANCELLED".equals(event.status())) {
            for (StreamSlot slot : Set.copyOf(orderStreams)) {
                try {
                    slot.emitter.complete();
                } catch (Exception e) {
                    log.debug("Error completing emitter for order {}: {}", orderId, e.getMessage());
                } finally {
                    closeSlot(orderId, slot);
                }
            }
        }
    }

    private void drain(UUID orderId, StreamSlot slot) {
        try {
            while (!Thread.currentThread().isInterrupted() && !slot.closed.get()) {
                TrackEvent event = slot.queue.poll(1, TimeUnit.SECONDS);
                if (event == null) {
                    continue;
                }
                if (slot.closed.get()) {
                    break;
                }
                try {
                    slot.emitter.send(SseEmitter.event().data(event));
                } catch (IOException | IllegalStateException e) {
                    log.debug("Closing stream for order {}: {}", orderId, e.getMessage());
                    closeSlot(orderId, slot);
                    try {
                        slot.emitter.completeWithError(e);
                    } catch (Exception ignored) {
                        // Already completed
                    }
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void sendHeartbeat(UUID orderId, StreamSlot slot) {
        if (slot.closed.get()) {
            return;
        }
        try {
            slot.emitter.send(SseEmitter.event().comment("keep-alive"));
        } catch (IOException | IllegalStateException e) {
            log.debug("Heartbeat failed for order {}: {}", orderId, e.getMessage());
            closeSlot(orderId, slot);
            try {
                slot.emitter.completeWithError(e);
            } catch (Exception ignored) {
                // Already completed
            }
        }
    }

    /**
     * Explicit close helper for tests/shutdown when no Servlet container fires SseEmitter.onCompletion.
     */
    public void close(UUID orderId, SseEmitter emitter) {
        Set<StreamSlot> orderStreams = streams.get(orderId);
        if (orderStreams == null) {
            return;
        }
        for (StreamSlot slot : Set.copyOf(orderStreams)) {
            if (slot.emitter == emitter) {
                try {
                    emitter.complete();
                } catch (Exception ignored) {
                    // Already completed
                } finally {
                    closeSlot(orderId, slot);
                }
            }
        }
    }

    private void closeSlot(UUID orderId, StreamSlot slot) {
        if (!slot.closed.compareAndSet(false, true)) {
            return;
        }
        if (slot.heartbeat != null) {
            slot.heartbeat.cancel(false);
        }
        Set<StreamSlot> orderStreams = streams.get(orderId);
        if (orderStreams != null) {
            orderStreams.remove(slot);
            if (orderStreams.isEmpty()) {
                streams.remove(orderId);
            }
        }
        connectionCount.decrementAndGet();
    }

    private static final class StreamSlot {
        final SseEmitter emitter;
        final ArrayBlockingQueue<TrackEvent> queue;
        final java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean(false);
        volatile ScheduledFuture<?> heartbeat;

        StreamSlot(SseEmitter emitter, ArrayBlockingQueue<TrackEvent> queue) {
            this.emitter = emitter;
            this.queue = queue;
        }
    }
}
