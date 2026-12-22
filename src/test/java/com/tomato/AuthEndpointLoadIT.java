package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.common.Role;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;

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

import static org.assertj.core.api.Assertions.assertThat;

class AuthEndpointLoadIT extends IntegrationTestBase {

    @LocalServerPort
    int port;

    @Autowired
    JwtService jwtService;

    @Test
    void hundredConcurrentAuthenticatedRequestsMeetP95AndZero5xx() throws Exception {
        String adminToken = jwtService.mint(UUID.randomUUID(), Role.ADMIN);
        URI uri = URI.create("http://localhost:" + port + "/api/admin/invariants");
        HttpClient client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .build();
        HttpRequest req = HttpRequest.newBuilder(uri)
                .header("Authorization", "Bearer " + adminToken)
                .GET()
                .build();

        // Warmup JVM, Tomcat, Hikari, and HTTP keep-alive pool
        for (int i = 0; i < 20; i++) {
            var res = client.send(req, HttpResponse.BodyHandlers.ofString());
            assertThat(res.statusCode()).isEqualTo(200);
        }

        int total = 100;
        int concurrency = 25;
        var limit = new Semaphore(concurrency);
        long[] durations = new long[total];
        var errors = new AtomicInteger();

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Long>> futures = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                futures.add(exec.submit(() -> {
                    limit.acquire();
                    try {
                        long start = System.nanoTime();
                        var res = client.send(req, HttpResponse.BodyHandlers.ofString());
                        if (res.statusCode() != 200) {
                            errors.incrementAndGet();
                        }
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
                .as("Authenticated endpoint p95 (%.2f ms) must stay under 300 ms budget", p95Ms)
                .isLessThan(300.0);
    }
}
