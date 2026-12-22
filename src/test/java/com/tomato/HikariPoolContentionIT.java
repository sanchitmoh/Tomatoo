package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.common.Role;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;

import javax.sql.DataSource;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class HikariPoolContentionIT extends IntegrationTestBase {

    @Autowired
    TestRestTemplate rest;

    @Autowired
    JwtService jwtService;

    @Autowired
    DataSource dataSource;

    @Test
    void sixtyVirtualThreadsShareTwentyConnectionsWithoutLeaks() throws Exception {
        String adminToken = jwtService.mint(UUID.randomUUID(), Role.ADMIN);
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(adminToken);

        int threads = 60;
        var gate = new CountDownLatch(1);
        var ok = new AtomicInteger();

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(exec.submit(() -> {
                    gate.await();
                    ResponseEntity<String> res = rest.exchange(
                            "/api/admin/invariants", HttpMethod.GET, new HttpEntity<>(headers), String.class);
                    if (res.getStatusCode().value() == 200) ok.incrementAndGet();
                    return null;
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) f.get();
        }

        assertThat(ok.get()).isEqualTo(threads);
        if (dataSource instanceof HikariDataSource hikari) {
            assertThat(hikari.getMaximumPoolSize()).isEqualTo(20);
            assertThat(hikari.getHikariPoolMXBean().getActiveConnections()).isZero();
        }
    }
}
