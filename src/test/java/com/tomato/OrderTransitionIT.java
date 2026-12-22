package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.ordering.OrderStatus;
import com.tomato.ordering.OrderView;
import com.tomato.ordering.PaymentStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static com.tomato.Phase2TestFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class OrderTransitionIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    @Test
    void enforcesPaymentGateQueuesDispatchOnReadyAndHandlesCancelRules() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.076, 72.877);
        var admin = createAdmin(jdbc, jwt);

        UUID orderId = createOrder(customer, restaurant, 20000);

        // ACCEPTED before PAID -> 409 PAYMENT_REQUIRED
        ResponseEntity<String> unpaid = postStatus(orderId, restaurant.token(), "ACCEPTED", null);
        assertThat(unpaid.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(unpaid.getBody()).contains("PAYMENT_REQUIRED");

        // Pay via webhook
        payOrder(orderId, 20000);

        // PLACED -> ACCEPTED -> repeat ACCEPTED (200 no-op) -> READY
        assertThat(postStatus(orderId, restaurant.token(), "ACCEPTED", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(postStatus(orderId, restaurant.token(), "ACCEPTED", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(postStatus(orderId, restaurant.token(), "READY", null).getStatusCode()).isEqualTo(HttpStatus.OK);

        // Exactly 1 QUEUED dispatch job inserted
        Integer jobs = jdbc.queryForObject(
                "SELECT count(*) FROM dispatch_jobs WHERE order_id = ? AND status = 'QUEUED'", Integer.class, orderId);
        assertThat(jobs).isEqualTo(1);

        // Customer cannot cancel once READY
        assertThat(postStatus(orderId, customer.token(), "CANCELLED", "changed mind").getStatusCode())
                .isEqualTo(HttpStatus.FORBIDDEN);

        // Admin moves READY -> PICKED_UP -> cancel without reason (400) -> cancel with reason (200 REFUND_PENDING)
        assertThat(postStatus(orderId, admin.token(), "PICKED_UP", null).getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(postStatus(orderId, admin.token(), "CANCELLED", "").getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        ResponseEntity<OrderView> cancelled = postStatusView(orderId, admin.token(), "CANCELLED", "damaged in transit");
        assertThat(cancelled.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(cancelled.getBody().status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(cancelled.getBody().paymentStatus()).isEqualTo(PaymentStatus.REFUND_PENDING);

        // Verify append-only order_events trail recorded
        Integer events = jdbc.queryForObject("SELECT count(*) FROM order_events WHERE order_id = ?", Integer.class, orderId);
        assertThat(events).isGreaterThanOrEqualTo(5);
    }

    private UUID createOrder(Actor customer, Actor restaurant, long price) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(customer.token());
        h.set("Idempotency-Key", "tr-" + UUID.randomUUID());
        return rest.postForEntity("/api/orders", new HttpEntity<>(orderBody(restaurant.id(), 1, price), h), OrderView.class)
                .getBody().id();
    }

    private void payOrder(UUID orderId, long amount) {
        String raw = "{\"event_id\":\"evt-" + UUID.randomUUID() + "\",\"order_id\":\"" + orderId + "\",\"amount\":" + amount + "}";
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Signature", signNow(raw));
        assertThat(rest.postForEntity("/api/payments/webhook", new HttpEntity<>(raw, h), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    private ResponseEntity<String> postStatus(UUID orderId, String token, String status, String reason) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        String body = reason == null ? "{\"status\":\"" + status + "\"}" : "{\"status\":\"" + status + "\",\"reason\":\"" + reason + "\"}";
        return rest.postForEntity("/api/orders/" + orderId + "/status", new HttpEntity<>(body, h), String.class);
    }

    private ResponseEntity<OrderView> postStatusView(UUID orderId, String token, String status, String reason) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        String body = "{\"status\":\"" + status + "\",\"reason\":\"" + reason + "\"}";
        return rest.postForEntity("/api/orders/" + orderId + "/status", new HttpEntity<>(body, h), OrderView.class);
    }
}
