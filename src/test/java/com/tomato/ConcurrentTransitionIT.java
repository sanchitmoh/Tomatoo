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

class ConcurrentTransitionIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    @Test
    void racingReadyAndCancelResolvesToExactlyOneWinner() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.076, 72.877);

        HttpHeaders ch = new HttpHeaders();
        ch.setContentType(MediaType.APPLICATION_JSON);
        ch.setBearerAuth(customer.token());
        ch.set("Idempotency-Key", "race-tr-" + UUID.randomUUID());
        UUID orderId = rest.postForEntity("/api/orders", new HttpEntity<>(orderBody(restaurant.id(), 1, 15000), ch), OrderView.class)
                .getBody().id();

        String pay = "{\"event_id\":\"evt-" + UUID.randomUUID() + "\",\"order_id\":\"" + orderId + "\",\"amount\":15000}";
        HttpHeaders wh = new HttpHeaders();
        wh.setContentType(MediaType.APPLICATION_JSON);
        wh.set("X-Signature", signNow(pay));
        rest.postForEntity("/api/payments/webhook", new HttpEntity<>(pay, wh), String.class);

        HttpHeaders rh = new HttpHeaders();
        rh.setContentType(MediaType.APPLICATION_JSON);
        rh.setBearerAuth(restaurant.token());
        rest.postForEntity("/api/orders/" + orderId + "/status", new HttpEntity<>("{\"status\":\"ACCEPTED\"}", rh), String.class);

        // 10 threads try READY while 10 threads try CANCELLED simultaneously
        var gate = new CountDownLatch(1);
        var errors5xx = new AtomicInteger();
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 20; i++) {
                String target = (i % 2 == 0) ? "READY" : "CANCELLED";
                String token = (i % 2 == 0) ? restaurant.token() : customer.token();
                futures.add(exec.submit(() -> {
                    gate.await();
                    HttpHeaders h = new HttpHeaders();
                    h.setContentType(MediaType.APPLICATION_JSON);
                    h.setBearerAuth(token);
                    var res = rest.postForEntity("/api/orders/" + orderId + "/status",
                            new HttpEntity<>("{\"status\":\"" + target + "\"}", h), String.class);
                    if (res.getStatusCode().is5xxServerError()) errors5xx.incrementAndGet();
                    return null;
                }));
            }
            gate.countDown();
            for (Future<?> f : futures) f.get();
        }

        assertThat(errors5xx.get()).isZero();
        String finalStatus = jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId);
        assertThat(finalStatus).isIn("READY", "CANCELLED");
    }
}
