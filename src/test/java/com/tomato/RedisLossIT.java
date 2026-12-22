package com.tomato;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.JwtService;
import com.tomato.common.Role;
import com.tomato.dispatch.OfferService;
import com.tomato.fleet.ActiveOrderIndex;
import com.tomato.fleet.LocationService;
import com.tomato.fleet.LocationStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.Set;
import java.util.UUID;

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static com.tomato.Phase3TestFixtures.clearRedis;
import static com.tomato.Phase3TestFixtures.insertOnlineRider;
import static com.tomato.Phase3TestFixtures.insertPaidReadyOrder;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "tomato.dispatch.schedulers-enabled=false")
class RedisLossIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired LocationStore locationStore;
    @Autowired LocationService locationService;
    @Autowired OfferService offerService;
    @Autowired JwtService jwt;

    @Test
    void flushingRedisMidDeliveryRebuildsActiveOrderSetOnNextPing() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0760, 72.8777);
        UUID orderId = insertPaidReadyOrder(jdbc, customer.id(), restaurant.id(), 19.0760, 72.8777);
        UUID offerId = UUID.randomUUID();

        jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", riderId);
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'PENDING', now() + interval '30 seconds')""",
                offerId, orderId, riderId);

        var riderActor = new AuthenticatedActor(riderId, Role.RIDER);
        offerService.accept(riderId, offerId, riderActor);

        assertThat(redis.opsForSet().isMember(ActiveOrderIndex.key(riderId), orderId.toString())).isTrue();

        // Simulate complete Redis wipe
        clearRedis(redis);
        assertThat(redis.hasKey(ActiveOrderIndex.key(riderId))).isFalse();

        // Next ping rebuilds from Postgres with sentinel "-"
        Set<UUID> rebuilt = locationService.ingestPing(riderId, 19.0765, 72.8780, System.currentTimeMillis(), riderActor);
        assertThat(rebuilt).containsExactly(orderId);
        assertThat(redis.opsForSet().isMember(ActiveOrderIndex.key(riderId), ActiveOrderIndex.SENTINEL)).isTrue();
        assertThat(redis.opsForSet().isMember(ActiveOrderIndex.key(riderId), orderId.toString())).isTrue();
    }
}
