package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.support.DelayFlagJob;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static com.tomato.Phase2TestFixtures.createAdmin;
import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static org.assertj.core.api.Assertions.assertThat;

class AdminDelaysIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired DelayFlagJob delayFlagJob;

    @Test
    void aggregatesDelaysFlagsOnceAndEnforcesAdminRole() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        var admin = createAdmin(jdbc, jwt);

        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, created_at)
                VALUES (?, ?, ?, 'PLACED', 'PENDING', 20000, 19.0760, 72.8777, 19.0860, 72.8877, now() - interval '15 minutes')""",
                orderId, customer.id(), restaurant.id());

        // Customer denied -> 403
        HttpHeaders custHeaders = new HttpHeaders();
        custHeaders.setBearerAuth(customer.token());
        assertThat(rest.exchange("/api/admin/delays", HttpMethod.GET, new HttpEntity<>(custHeaders), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);

        // Admin receives PAYMENT_PENDING delay
        HttpHeaders adminHeaders = new HttpHeaders();
        adminHeaders.setBearerAuth(admin.token());
        ResponseEntity<String> res = rest.exchange("/api/admin/delays", HttpMethod.GET, new HttpEntity<>(adminHeaders), String.class);
        assertThat(res.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(res.getBody()).contains("PAYMENT_PENDING", orderId.toString());

        // DelayFlagJob is idempotent per (order_id, reason)
        int first = delayFlagJob.flagDelayedOrders();
        int second = delayFlagJob.flagDelayedOrders();
        assertThat(first).isGreaterThanOrEqualTo(1);
        assertThat(second).isZero();

        Integer events = jdbc.queryForObject(
                "SELECT count(*) FROM order_events WHERE order_id = ? AND type = 'DELAY_FLAGGED' AND data->>'reason' = 'PAYMENT_PENDING'",
                Integer.class, orderId);
        assertThat(events).isEqualTo(1);
    }
}
