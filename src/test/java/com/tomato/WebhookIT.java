package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.ordering.OrderView;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.util.UUID;

import static com.tomato.Phase2TestFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "management.prometheus.metrics.export.enabled=true")
class WebhookIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    @Test
    void handlesAllWebhookBranchesAndUpdatesMetrics() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.076, 72.877);
        UUID orderId = createOrder(customer, restaurant, 18000);
        UUID cancelledOrderId = createOrder(customer, restaurant, 10000);

        // Cancel second order before payment arrives
        HttpHeaders ch = new HttpHeaders();
        ch.setContentType(MediaType.APPLICATION_JSON);
        ch.setBearerAuth(customer.token());
        rest.postForEntity("/api/orders/" + cancelledOrderId + "/status",
                new HttpEntity<>("{\"status\":\"CANCELLED\"}", ch), String.class);

        // 1. Bad signature -> 401
        String badBody = "{\"event_id\":\"e-bad\",\"order_id\":\"" + orderId + "\",\"amount\":18000}";
        ResponseEntity<String> bad = postWebhook(badBody, "t=" + Instant.now().getEpochSecond() + ",v1=0000");
        assertThat(bad.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(bad.getBody()).contains("BAD_SIGNATURE");

        // 2. Stale timestamp -> 401
        ResponseEntity<String> stale = postWebhook(badBody, sign(WEBHOOK_SECRET, Instant.now().getEpochSecond() - 400, badBody));
        assertThat(stale.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(stale.getBody()).contains("STALE_WEBHOOK");

        // 3. Amount mismatch -> 200 processed=false, outcome=AMOUNT_MISMATCH, order stays PENDING
        String mismatchEvt = "evt-mis-" + UUID.randomUUID();
        String mismatchBody = "{\"event_id\":\"" + mismatchEvt + "\",\"order_id\":\"" + orderId + "\",\"amount\":999}";
        ResponseEntity<String> mismatch = postWebhook(mismatchBody, signNow(mismatchBody));
        assertThat(mismatch.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(mismatch.getBody()).contains("AMOUNT_MISMATCH");
        assertThat(outcomeOf(mismatchEvt)).isEqualTo("AMOUNT_MISMATCH");
        assertThat(paymentStatusOf(orderId)).isEqualTo("PENDING");

        // 4. Unknown order -> 200 processed=false, outcome=UNKNOWN_ORDER
        String unknownEvt = "evt-unk-" + UUID.randomUUID();
        String unknownBody = "{\"event_id\":\"" + unknownEvt + "\",\"order_id\":\"" + UUID.randomUUID() + "\",\"amount\":1000}";
        ResponseEntity<String> unknown = postWebhook(unknownBody, signNow(unknownBody));
        assertThat(unknown.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(unknown.getBody()).contains("UNKNOWN_ORDER");
        assertThat(outcomeOf(unknownEvt)).isEqualTo("UNKNOWN_ORDER");

        // 5. Valid payment -> PAID
        String paidEvt = "evt-ok-" + UUID.randomUUID();
        String paidBody = "{\"event_id\":\"" + paidEvt + "\",\"order_id\":\"" + orderId + "\",\"amount\":18000}";
        ResponseEntity<String> paid = postWebhook(paidBody, signNow(paidBody));
        assertThat(paid.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(paid.getBody()).contains("\"outcome\":\"PAID\"");
        assertThat(outcomeOf(paidEvt)).isEqualTo("PAID");
        assertThat(paymentStatusOf(orderId)).isEqualTo("PAID");

        // 6. Replayed same event_id -> 200 duplicate=true
        ResponseEntity<String> dup = postWebhook(paidBody, signNow(paidBody));
        assertThat(dup.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(dup.getBody()).contains("\"duplicate\":true");

        // 7. Second charge under DIFFERENT event_id -> IGNORED
        String secondEvt = "evt-2nd-" + UUID.randomUUID();
        String secondBody = "{\"event_id\":\"" + secondEvt + "\",\"order_id\":\"" + orderId + "\",\"amount\":18000}";
        ResponseEntity<String> second = postWebhook(secondBody, signNow(secondBody));
        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(second.getBody()).contains("IGNORED");
        assertThat(outcomeOf(secondEvt)).isEqualTo("IGNORED");

        // 8. Payment on cancelled order -> REFUND_PENDING
        String refEvt = "evt-ref-" + UUID.randomUUID();
        String refBody = "{\"event_id\":\"" + refEvt + "\",\"order_id\":\"" + cancelledOrderId + "\",\"amount\":10000}";
        ResponseEntity<String> refund = postWebhook(refBody, signNow(refBody));
        assertThat(refund.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(refund.getBody()).contains("REFUND_PENDING");
        assertThat(paymentStatusOf(cancelledOrderId)).isEqualTo("REFUND_PENDING");

        // 9. Verify webhook_total Prometheus counters incremented (admin-authenticated) & secret never leaked
        var admin = createAdmin(jdbc, jwt);
        HttpHeaders ah = new HttpHeaders();
        ah.setBearerAuth(admin.token());
        String metrics = rest.exchange(
                "/actuator/prometheus",
                org.springframework.http.HttpMethod.GET,
                new HttpEntity<>(ah),
                String.class
        ).getBody();
        assertThat(metrics).contains("webhook_total");
        assertThat(metrics).doesNotContain(WEBHOOK_SECRET);
    }

    private UUID createOrder(Actor customer, Actor restaurant, long price) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(customer.token());
        h.set("Idempotency-Key", "wh-" + UUID.randomUUID());
        return rest.postForEntity("/api/orders", new HttpEntity<>(orderBody(restaurant.id(), 1, price), h), OrderView.class)
                .getBody().id();
    }

    private ResponseEntity<String> postWebhook(String rawBody, String sigHeader) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.set("X-Signature", sigHeader);
        return rest.postForEntity("/api/payments/webhook", new HttpEntity<>(rawBody, h), String.class);
    }

    private String outcomeOf(String eventId) {
        return jdbc.queryForObject("SELECT outcome FROM payment_events WHERE event_id = ?", String.class, eventId);
    }

    private String paymentStatusOf(UUID orderId) {
        return jdbc.queryForObject("SELECT payment_status FROM orders WHERE id = ?", String.class, orderId);
    }
}
