package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.ordering.OrderView;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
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

class ConcurrentWebhookIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    @Test
    void twentyParallelDuplicateWebhooksProcessExactlyOnce() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.076, 72.877);

        HttpHeaders ch = new HttpHeaders();
        ch.setContentType(MediaType.APPLICATION_JSON);
        ch.setBearerAuth(customer.token());
        ch.set("Idempotency-Key", "cwh-" + UUID.randomUUID());
        UUID orderId = rest.postForEntity("/api/orders", new HttpEntity<>(orderBody(restaurant.id(), 1, 14000), ch), OrderView.class)
                .getBody().id();

        String evtId = "evt-race-" + UUID.randomUUID();
        String raw = "{\"event_id\":\"" + evtId + "\",\"order_id\":\"" + orderId + "\",\"amount\":14000}";
        String sig = signNow(raw);

        var gate = new CountDownLatch(1);
        var processed = new AtomicInteger();
        var duplicates = new AtomicInteger();

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                futures.add(exec.submit(() -> {
                    gate.await();
                    HttpHeaders h = new HttpHeaders();
                    h.setContentType(MediaType.APPLICATION_JSON);
                    h.set("X-Signature", sig);
                    var res = rest.postForEntity("/api/payments/webhook", new HttpEntity<>(raw, h), String.class);
                    if (res.getBody() != null && res.getBody().contains("\"processed\":true")) processed.incrementAndGet();
                    else if (res.getBody() != null && res.getBody().contains("\"duplicate\":true")) duplicates.incrementAndGet();
                    return null;
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) f.get();
        }

        assertThat(processed.get()).isEqualTo(1);
        assertThat(duplicates.get()).isEqualTo(19);
    }
}
