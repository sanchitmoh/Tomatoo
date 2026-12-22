package com.tomato;

import com.tomato.common.JwtService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import static com.tomato.Phase2TestFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    @Test
    void twentyParallelCreatesProduceOneOrderAndRejectReusedKeyWithDifferentBody() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var otherCustomer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.076, 72.877);
        String key = "idem-" + UUID.randomUUID();
        String body = orderBody(restaurant.id(), 2, 12000);

        int threads = 20;
        var gate = new CountDownLatch(1);
        var created = new AtomicInteger();
        var replayed = new AtomicInteger();
        var unexpected = new AtomicInteger();

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(exec.submit(() -> {
                    gate.await();
                    HttpHeaders h = new HttpHeaders();
                    h.setContentType(MediaType.APPLICATION_JSON);
                    h.setBearerAuth(customer.token());
                    h.set("Idempotency-Key", key);
                    ResponseEntity<String> res = rest.postForEntity("/api/orders", new HttpEntity<>(body, h), String.class);
                    if (res.getStatusCode().value() == 201) {
                        created.incrementAndGet();
                    } else if (res.getStatusCode().value() == 200 && "true".equals(res.getHeaders().getFirst("Idempotent-Replayed"))) {
                        replayed.incrementAndGet();
                    } else {
                        unexpected.incrementAndGet();
                    }
                    return null;
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) f.get();
        }

        assertThat(created.get()).isEqualTo(1);
        assertThat(replayed.get()).isEqualTo(threads - 1);
        assertThat(unexpected.get()).isZero();

        Integer count = jdbc.queryForObject("SELECT count(*) FROM orders WHERE customer_id = ?", Integer.class, customer.id());
        assertThat(count).isEqualTo(1);

        // Same key with different body -> 422 IDEMPOTENCY_KEY_REUSED
        HttpHeaders mismatch = new HttpHeaders();
        mismatch.setContentType(MediaType.APPLICATION_JSON);
        mismatch.setBearerAuth(customer.token());
        mismatch.set("Idempotency-Key", key);
        ResponseEntity<String> reused = rest.postForEntity("/api/orders", new HttpEntity<>(orderBody(restaurant.id(), 5, 12000), mismatch), String.class);
        assertThat(reused.getStatusCode().value()).isEqualTo(422);
        assertThat(reused.getBody()).contains("IDEMPOTENCY_KEY_REUSED");

        // Same key string for a DIFFERENT customer succeeds with 201
        HttpHeaders other = new HttpHeaders();
        other.setContentType(MediaType.APPLICATION_JSON);
        other.setBearerAuth(otherCustomer.token());
        other.set("Idempotency-Key", key);
        assertThat(rest.postForEntity("/api/orders", new HttpEntity<>(body, other), String.class)
                .getStatusCode().value()).isEqualTo(201);
    }
}
