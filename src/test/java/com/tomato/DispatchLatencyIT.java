package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.fleet.LocationStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static com.tomato.Phase3TestFixtures.clearRedis;
import static com.tomato.Phase3TestFixtures.insertOnlineRider;
import static com.tomato.Phase3TestFixtures.insertPaidReadyOrder;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs with schedulers/LISTEN ENABLED to verify end-to-end READY -> offer latency under 2 s.
 */
@TestPropertySource(properties = "tomato.dispatch.schedulers-enabled=true")
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class DispatchLatencyIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired LocationStore locationStore;
    @Autowired JwtService jwt;

    @BeforeEach
    void resetRedis() {
        jdbc.update("UPDATE dispatch_jobs SET status = 'DONE' WHERE status = 'QUEUED'");
        clearRedis(redis);
    }

    @Test
    void readyOrderReceivesOfferWithinTwoSecondsViaListenNotify() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0761, 72.8778);
        UUID orderId = insertPaidReadyOrder(jdbc, customer.id(), restaurant.id(), 19.0760, 72.8777);
        jdbc.queryForObject("SELECT pg_notify('dispatch', '')", Object.class);

        long deadline = System.currentTimeMillis() + 2_000L;
        Integer offers = 0;
        while (System.currentTimeMillis() < deadline) {
            offers = jdbc.queryForObject(
                    "SELECT count(*) FROM offers WHERE order_id = ? AND rider_id = ? AND status = 'PENDING'",
                    Integer.class, orderId, riderId
            );
            if (offers != null && offers == 1) break;
            Thread.sleep(25);
        }
        assertThat(offers).isEqualTo(1);
    }
}
