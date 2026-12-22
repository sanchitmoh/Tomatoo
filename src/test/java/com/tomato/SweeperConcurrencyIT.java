package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.dispatch.ExpirySweeper;
import com.tomato.fleet.LocationStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static com.tomato.Phase3TestFixtures.insertOnlineRider;
import static com.tomato.Phase3TestFixtures.insertPaidReadyOrder;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "tomato.dispatch.schedulers-enabled=false")
class SweeperConcurrencyIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired LocationStore locationStore;
    @Autowired ExpirySweeper sweeper;
    @Autowired JwtService jwt;

    @Test
    void twoConcurrentSweepersExpireFiveHundredOffersWithNoDeadlockOrDoubleRelease() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);

        for (int i = 0; i < 500; i++) {
            UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0760, 72.8777);
            UUID orderId = insertPaidReadyOrder(jdbc, customer.id(), restaurant.id(), 19.0760, 72.8777);
            jdbc.update("DELETE FROM dispatch_jobs WHERE order_id = ?", orderId);
            jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", riderId);
            jdbc.update("""
                    INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                    VALUES (?, ?, ?, 'PENDING', now() - interval '10 seconds')""",
                    UUID.randomUUID(), orderId, riderId);
        }

        var gate = new CountDownLatch(1);
        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Integer> s1 = exec.submit(() -> {
                gate.await();
                int total = 0;
                int n;
                do { n = sweeper.sweepOnce(); total += n; } while (n > 0);
                return total;
            });
            Future<Integer> s2 = exec.submit(() -> {
                gate.await();
                int total = 0;
                int n;
                do { n = sweeper.sweepOnce(); total += n; } while (n > 0);
                return total;
            });
            gate.countDown();
            assertThat(s1.get() + s2.get()).isGreaterThanOrEqualTo(500);
        }

        // Drain any leftovers if advisory lock skipped one tick
        while (sweeper.sweepOnce() > 0) {}

        Integer remaining = jdbc.queryForObject(
                "SELECT count(*) FROM offers WHERE status = 'PENDING' AND expires_at <= now()", Integer.class);
        assertThat(remaining).isZero();
        assertThat(invariantService.checkAll().allZero()).isTrue();
    }
}
