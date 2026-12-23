package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.common.RetentionJob;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static com.tomato.Phase2TestFixtures.createRider;
import static org.assertj.core.api.Assertions.assertThat;

class RetentionJobIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired RetentionJob retentionJob;

    @Test
    void deletesOldDoneJobsAndKeysArchivesOnlyTerminalOffersAndEvents() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.076, 72.877);
        var rider = createRider(jdbc, jwt);

        UUID deliveredOrder = UUID.randomUUID();
        UUID activeOrder = UUID.randomUUID();

        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, created_at)
                VALUES (?, ?, ?, 'DELIVERED', 'PAID', 10000, 19.076, 72.877, 19.08, 72.88, now() - interval '100 days')""",
                deliveredOrder, customer.id(), restaurant.id());
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, created_at)
                VALUES (?, ?, ?, 'READY', 'PAID', 10000, 19.076, 72.877, 19.08, 72.88, now() - interval '100 days')""",
                activeOrder, customer.id(), restaurant.id());

        // Old DONE job (deleted) + old idempotency key (deleted)
        jdbc.update("INSERT INTO dispatch_jobs (order_id, status, run_at) VALUES (?, 'DONE', now() - interval '10 days')", deliveredOrder);
        jdbc.update("INSERT INTO idempotency_keys (customer_id, key, request_hash, order_id, created_at) VALUES (?, 'old-key', 'h', ?, now() - interval '10 days')",
                customer.id(), deliveredOrder);

        // Old COMPLETED offer (archived) + old PENDING offer (MUST NOT be archived!)
        UUID completedOffer = UUID.randomUUID();
        UUID pendingOffer = UUID.randomUUID();
        jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", rider.id());
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, created_at, expires_at)
                VALUES (?, ?, ?, 'COMPLETED', now() - interval '100 days', now() - interval '99 days')""",
                completedOffer, deliveredOrder, rider.id());
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, created_at, expires_at)
                VALUES (?, ?, ?, 'PENDING', now() - interval '100 days', now() + interval '30 seconds')""",
                pendingOffer, activeOrder, rider.id());

        // Old order_events: delivered (archived) vs active (kept)
        jdbc.update("INSERT INTO order_events (order_id, type, actor, data, at) VALUES (?, 'OLD_DONE', 'test', '{}'::jsonb, now() - interval '100 days')", deliveredOrder);
        jdbc.update("INSERT INTO order_events (order_id, type, actor, data, at) VALUES (?, 'OLD_ACTIVE', 'test', '{}'::jsonb, now() - interval '100 days')", activeOrder);

        var report = retentionJob.runRetention();

        assertThat(report.jobsDeleted()).isGreaterThanOrEqualTo(1);
        assertThat(report.keysDeleted()).isGreaterThanOrEqualTo(1);
        assertThat(report.offersArchived()).isGreaterThanOrEqualTo(1);
        assertThat(report.eventsArchived()).isGreaterThanOrEqualTo(1);

        // Completed offer moved to archive; PENDING offer kept alive
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offers_archive WHERE id = ?", Integer.class, completedOffer)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM offers WHERE id = ?", Integer.class, pendingOffer)).isEqualTo(1);

        // Delivered event archived; active event kept
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_events_archive WHERE order_id = ?", Integer.class, deliveredOrder)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM order_events WHERE order_id = ?", Integer.class, activeOrder)).isEqualTo(1);
    }
}
