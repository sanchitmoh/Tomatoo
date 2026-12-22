package com.tomato;

import com.tomato.common.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

import static com.tomato.Phase2TestFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class OrderCreateLoadIT extends IntegrationTestBase {

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    @Test
    void hundredConcurrentOrderCreatesMeet150msP95Budget() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.076, 72.877);
        URI uri = URI.create("http://localhost:" + port + "/api/orders");
        String body = orderBody(restaurant.id(), 2, 12000);
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

        // Warmup
        for (int i = 0; i < 15; i++) {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + customer.token())
                    .header("Idempotency-Key", "warm-" + i + "-" + UUID.randomUUID())
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            assertThat(client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(201);
        }

        int total = 100;
        var limit = new Semaphore(20);
        long[] durations = new long[total];
        var errors = new AtomicInteger();

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Long>> futures = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                int idx = i;
                futures.add(exec.submit(() -> {
                    limit.acquire();
                    try {
                        HttpRequest req = HttpRequest.newBuilder(uri)
                                .header("Content-Type", "application/json")
                                .header("Authorization", "Bearer " + customer.token())
                                .header("Idempotency-Key", "load-" + idx + "-" + UUID.randomUUID())
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build();
                        long start = System.nanoTime();
                        var res = client.send(req, HttpResponse.BodyHandlers.ofString());
                        if (res.statusCode() != 201) errors.incrementAndGet();
                        return System.nanoTime() - start;
                    } finally {
                        limit.release();
                    }
                }));
            }
            for (int i = 0; i < total; i++) {
                durations[i] = futures.get(i).get();
            }
        }

        Arrays.sort(durations);
        double p95Ms = durations[(int) (total * 0.95)] / 1_000_000.0;

        assertThat(errors.get()).isZero();
        assertThat(p95Ms)
                .as("Create order p95 (%.2f ms) must stay under Section 4 150 ms budget", p95Ms)
                .isLessThan(150.0);
    }
}
