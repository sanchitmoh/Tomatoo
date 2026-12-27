package com.tomato;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.JwtService;
import com.tomato.common.Role;
import com.tomato.support.GroundingVerifier;
import com.tomato.support.SupportAgent;
import com.tomato.support.SupportProperties;
import com.tomato.support.SupportTools;
import com.tomato.support.TemplateSupportModel;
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

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static org.assertj.core.api.Assertions.assertThat;

class SupportGroundingIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired SupportTools tools;
    @Autowired TemplateSupportModel templateModel;
    @Autowired GroundingVerifier verifier;

    @Test
    void lifecycleStatusesAreGroundedAndForeignOrderReturns404() {
        var customer = createCustomer(jdbc, jwt);
        var otherCustomer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);

        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, accepted_at, ready_at)
                VALUES (?, ?, ?, 'READY', 'PAID', 20000, 19.0760, 72.8777, 19.0860, 72.8877,
                        now() - interval '10 minutes', now() - interval '2 minutes')""",
                orderId, customer.id(), restaurant.id());

        // True status present, no other status word present
        ResponseEntity<String> res = ask(customer.token(), orderId, "What is the status of my order?");
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).contains("READY");
        assertThat(res.getBody()).doesNotContain("DELIVERED", "CANCELLED", "PICKED_UP");

        // Foreign customer gets 404
        ResponseEntity<String> foreign = ask(otherCustomer.token(), orderId, "Where is this order?");
        assertThat(foreign.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // User with no active orders gets honest reply
        ResponseEntity<String> none = ask(otherCustomer.token(), null, "Where is my order?");
        assertThat(none.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(none.getBody()).containsIgnoringCase("no active orders");

        // Question over 500 chars -> 400 VALIDATION_FAILED
        ResponseEntity<String> tooLong = ask(customer.token(), orderId, "a".repeat(501));
        assertThat(tooLong.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(tooLong.getBody()).contains("VALIDATION_FAILED");
    }

    @Test
    void lyingLlmDraftTriggersTemplateFallback() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng)
                VALUES (?, ?, ?, 'PLACED', 'PENDING', 20000, 19.0760, 72.8777, 19.0860, 72.8877)""",
                orderId, customer.id(), restaurant.id());

        var lyingAgent = new SupportAgent(
                tools,
                (q, facts) -> "Your order is DELIVERED and arrives in 99 minutes.",
                templateModel,
                verifier,
                new SupportProperties("openai/gpt-4o-mini", "fake-key-for-stub")
        );

        var response = lyingAgent.ask(orderId, "status?", new AuthenticatedActor(customer.id(), Role.CUSTOMER));
        assertThat(response.grounded()).isFalse();
        assertThat(response.answer()).contains("PLACED");
        assertThat(response.answer()).doesNotContain("DELIVERED");
        assertThat(response.toolsUsed()).containsExactly("get_order", "get_rider_progress", "get_dispatch_history", "classify_delay");
    }

    private ResponseEntity<String> ask(String token, UUID orderId, String question) {
        HttpHeaders h = new HttpHeaders();
        h.setContentType(MediaType.APPLICATION_JSON);
        h.setBearerAuth(token);
        String body = orderId == null
                ? "{\"question\":\"" + question + "\"}"
                : "{\"order_id\":\"" + orderId + "\",\"question\":\"" + question + "\"}";
        return rest.postForEntity("/api/support/ask", new HttpEntity<>(body, h), String.class);
    }
}
