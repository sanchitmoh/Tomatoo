package com.tomato;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SchemaMigrationIT extends IntegrationTestBase {

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void enforcesAllFiveDatabaseInvariantsAndConstraints() {
        UUID customerId = insertUser("customer");
        UUID otherCustomerId = insertUser("customer");
        UUID restaurantId = insertRestaurant();
        UUID riderA = insertRider(2);
        UUID riderB = insertRider(2);
        UUID orderId = insertOrder(customerId, restaurantId, "PLACED", "PENDING", 25000);

        // Invariant 2: riders.reserved cannot exceed capacity or go negative
        assertThatThrownBy(() -> jdbc.update("UPDATE riders SET reserved = 3 WHERE id = ?", riderA))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("UPDATE riders SET reserved = -1 WHERE id = ?", riderA))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Invariant 4: cannot move to ACCEPTED/READY/PICKED_UP/DELIVERED while payment_status != 'PAID'
        for (String status : new String[]{"ACCEPTED", "READY", "PICKED_UP", "DELIVERED"}) {
            assertThatThrownBy(() -> jdbc.update("UPDATE orders SET status = ? WHERE id = ?", status, orderId))
                    .isInstanceOf(DataIntegrityViolationException.class);
        }

        // Invariant 5: duplicate (customer_id, key) rejected; same key for different customer allowed
        jdbc.update("INSERT INTO idempotency_keys (customer_id, key, request_hash, order_id) VALUES (?, 'k1', 'h1', ?)", customerId, orderId);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO idempotency_keys (customer_id, key, request_hash, order_id) VALUES (?, 'k1', 'h1', ?)", customerId, orderId))
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("INSERT INTO idempotency_keys (customer_id, key, request_hash, order_id) VALUES (?, 'k1', 'h1', ?)", otherCustomerId, orderId);

        // Invariant 1a: at most one PENDING offer per order
        UUID offer1 = UUID.randomUUID();
        jdbc.update("INSERT INTO offers (id, order_id, rider_id, status, expires_at) VALUES (?, ?, ?, 'PENDING', now() + interval '30 seconds')",
                offer1, orderId, riderA);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO offers (id, order_id, rider_id, status, expires_at) VALUES (?, ?, ?, 'PENDING', now() + interval '30 seconds')",
                UUID.randomUUID(), orderId, riderB))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Invariant 1b: at most one ACCEPTED/COMPLETED offer per order
        jdbc.update("UPDATE offers SET status = 'ACCEPTED' WHERE id = ?", offer1);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO offers (id, order_id, rider_id, status, expires_at) VALUES (?, ?, ?, 'ACCEPTED', now() + interval '30 seconds')",
                UUID.randomUUID(), orderId, riderB))
                .isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("UPDATE offers SET status = 'COMPLETED' WHERE id = ?", offer1);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO offers (id, order_id, rider_id, status, expires_at) VALUES (?, ?, ?, 'ACCEPTED', now() + interval '30 seconds')",
                UUID.randomUUID(), orderId, riderB))
                .isInstanceOf(DataIntegrityViolationException.class);

        // dispatch_jobs: at most one QUEUED job per order + status CHECK
        jdbc.update("INSERT INTO dispatch_jobs (order_id, status) VALUES (?, 'QUEUED')", orderId);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO dispatch_jobs (order_id, status) VALUES (?, 'QUEUED')", orderId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO dispatch_jobs (order_id, status) VALUES (?, 'BOGUS')", orderId))
                .isInstanceOf(DataIntegrityViolationException.class);

        // payment_events: allows unknown order_id (no FK), rejects invalid outcome & null amount
        jdbc.update("INSERT INTO payment_events (event_id, order_id, amount, outcome) VALUES (?, ?, 1000, 'UNKNOWN_ORDER')",
                "evt-" + UUID.randomUUID(), UUID.randomUUID());
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO payment_events (event_id, order_id, amount, outcome) VALUES (?, ?, 1000, 'BAD')",
                "evt-" + UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO payment_events (event_id, order_id, amount, outcome) VALUES (?, ?, NULL, 'RECEIVED')",
                "evt-" + UUID.randomUUID(), UUID.randomUUID()))
                .isInstanceOf(DataIntegrityViolationException.class);

        // order_items checks
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO order_items (order_id, line_no, name, qty, unit_price) VALUES (?, 1, 'Dosa', 0, 100)", orderId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO order_items (order_id, line_no, name, qty, unit_price) VALUES (?, 1, 'Dosa', 1, -1)", orderId))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Clean up offer/job so AfterEach invariant check passes (offer1 is COMPLETED, reserved=0)
        assertThat(invariantService.checkAll().allZero()).isTrue();
    }

    private UUID insertUser(String role) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, role, name) VALUES (?, ?, ?)", id, role, role + "-test");
        return id;
    }

    private UUID insertRestaurant() {
        UUID id = insertUser("restaurant");
        jdbc.update("INSERT INTO restaurants (id, name, lat, lng) VALUES (?, 'Test Kitchen', 19.076, 72.877)", id);
        return id;
    }

    private UUID insertRider(int capacity) {
        UUID id = insertUser("rider");
        jdbc.update("INSERT INTO riders (id, capacity, reserved) VALUES (?, ?, 0)", id, capacity);
        return id;
    }

    private UUID insertOrder(UUID customerId, UUID restaurantId, String status, String paymentStatus, long total) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng)
                VALUES (?, ?, ?, ?, ?, ?, 19.076, 72.877, 19.080, 72.880)""",
                id, customerId, restaurantId, status, paymentStatus, total);
        return id;
    }
}
