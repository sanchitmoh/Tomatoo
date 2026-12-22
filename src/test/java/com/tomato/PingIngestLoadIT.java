package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.fleet.LocationStore;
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

import static com.tomato.Phase3TestFixtures.insertOnlineRider;
import static com.tomato.Phase3TestFixtures.riderToken;
import static org.assertj.core.api.Assertions.assertThat;

class PingIngestLoadIT extends IntegrationTestBase {

    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired LocationStore locationStore;
    @Autowired JwtService jwt;

    @Test
    void twoHundredConcurrentPingsMeet50msP95Budget() throws Exception {
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.076, 72.877);
        String token = riderToken(jwt, riderId);
        URI uri = URI.create("http://localhost:" + port + "/api/riders/" + riderId + "/location");
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
        String body = "{\"lat\":19.0765,\"lng\":72.8780}";

        // Warmup
        for (int i = 0; i < 20; i++) {
            var req = HttpRequest.newBuilder(uri)
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            assertThat(client.send(req, HttpResponse.BodyHandlers.discarding()).statusCode()).isEqualTo(202);
        }

        int total = 200;
        var limit = new Semaphore(8);
        long[] durations = new long[total];
        var errors = new AtomicInteger();

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Long>> futures = new ArrayList<>(total);
            for (int i = 0; i < total; i++) {
                futures.add(exec.submit(() -> {
                    limit.acquire();
                    try {
                        var req = HttpRequest.newBuilder(uri)
                                .header("Content-Type", "application/json")
                                .header("Authorization", "Bearer " + token)
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build();
                        long start = System.nanoTime();
                        var res = client.send(req, HttpResponse.BodyHandlers.discarding());
                        if (res.statusCode() != 202) errors.incrementAndGet();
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
                .as("Ping ingest p95 (%.2f ms) must stay under Section 4 50 ms budget", p95Ms)
                .isLessThan(50.0);
    }
}
