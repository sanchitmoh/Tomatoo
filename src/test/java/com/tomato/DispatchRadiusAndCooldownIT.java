package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.dispatch.CandidateFinder;
import com.tomato.fleet.LocationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.time.Instant;
import java.util.UUID;

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static com.tomato.Phase3TestFixtures.clearRedis;
import static com.tomato.Phase3TestFixtures.insertOnlineRider;
import static com.tomato.Phase3TestFixtures.insertPaidReadyOrder;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "tomato.dispatch.schedulers-enabled=false")
class DispatchRadiusAndCooldownIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired LocationStore locationStore;
    @Autowired CandidateFinder candidateFinder;
    @Autowired JwtService jwt;

    @BeforeEach
    void resetRedis() {
        clearRedis(redis);
    }

    @Test
    void searchesAt5kmAfter20sFromReadyAtEvenWhenJobAttemptIsZero() {
        // Ensure non-surge baseline so initial search radius is 3 km (not widened to 5 km by leftover READY orders).
        jdbc.update("UPDATE orders SET status = 'CANCELLED' WHERE status = 'READY' AND rider_id IS NULL");
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        // ~4.0 km north of restaurant (outside 3 km, inside 5 km)
        UUID farRider = insertOnlineRider(jdbc, locationStore, 2, 19.1120, 72.8777);
        UUID orderId = insertPaidReadyOrder(jdbc, customer.id(), restaurant.id(), 19.0760, 72.8777);

        // Freshly ready -> 3 km radius misses far rider
        assertThat(candidateFinder.findCandidates(orderId, 19.0760, 72.8777, Instant.now())).isEmpty();

        // ready_at 35s ago -> 5 km radius finds far rider even with fresh job attempt=0
        assertThat(candidateFinder.findCandidates(orderId, 19.0760, 72.8777, Instant.now().minusSeconds(35)))
                .extracting(CandidateFinder.Candidate::riderId)
                .containsExactly(farRider);
    }

    @Test
    void riderExcludedDuringTwoMinuteCooldownAndEligibleAfter() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0760, 72.8777);
        UUID orderId = insertPaidReadyOrder(jdbc, customer.id(), restaurant.id(), 19.0760, 72.8777);

        // Expired offer 30 s ago -> still inside 2-min cooldown
        UUID offerId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, created_at, expires_at)
                VALUES (?, ?, ?, 'EXPIRED', now() - interval '30 seconds', now() - interval '1 second')""",
                offerId, orderId, riderId);
        assertThat(candidateFinder.findCandidates(orderId, 19.0760, 72.8777, Instant.now())).isEmpty();

        // Move offer created_at past 2 minutes -> rider is eligible again
        jdbc.update("UPDATE offers SET created_at = now() - interval '125 seconds' WHERE id = ?", offerId);
        assertThat(candidateFinder.findCandidates(orderId, 19.0760, 72.8777, Instant.now()))
                .extracting(CandidateFinder.Candidate::riderId)
                .containsExactly(riderId);
    }
}
