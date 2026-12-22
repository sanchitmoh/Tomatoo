package com.tomato;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.JwtService;
import com.tomato.common.Role;
import com.tomato.common.TomatoException;
import com.tomato.dispatch.ExpirySweeper;
import com.tomato.dispatch.OfferService;
import com.tomato.fleet.LocationStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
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
class AcceptVsExpiryIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired LocationStore locationStore;
    @Autowired OfferService offerService;
    @Autowired ExpirySweeper sweeper;
    @Autowired JwtService jwt;

    @Test
    void twoHundredRoundsOfAcceptRacingExpiryAlwaysHaveExactlyOneWinner() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);

        try (var exec = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int round = 0; round < 200; round++) {
                UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0760, 72.8777);
                UUID orderId = insertPaidReadyOrder(jdbc, customer.id(), restaurant.id(), 19.0760, 72.8777);
                UUID offerId = UUID.randomUUID();

                jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", riderId);
                // Set expires_at right at the boundary so accept and sweeper race on the DB clock.
                jdbc.update("""
                        INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                        VALUES (?, ?, ?, 'PENDING', now() - interval '1 millisecond')""",
                        offerId, orderId, riderId);

                var gate = new CountDownLatch(1);
                Future<Boolean> acceptF = exec.submit(() -> {
                    gate.await();
                    try {
                        offerService.accept(riderId, offerId, new AuthenticatedActor(riderId, Role.RIDER));
                        return true;
                    } catch (TomatoException ex) {
                        return false;
                    }
                });
                Future<Integer> sweepF = exec.submit(() -> {
                    gate.await();
                    return sweeper.sweepOnce();
                });
                gate.countDown();

                boolean accepted = acceptF.get();
                int expired = sweepF.get();
                assertThat(accepted && expired > 0).isFalse();

                String status = jdbc.queryForObject("SELECT status FROM offers WHERE id = ?", String.class, offerId);
                Integer reserved = jdbc.queryForObject("SELECT reserved FROM riders WHERE id = ?", Integer.class, riderId);
                if ("EXPIRED".equals(status)) {
                    assertThat(reserved).isZero();
                } else {
                    assertThat(status).isEqualTo("ACCEPTED");
                    assertThat(reserved).isEqualTo(1);
                }
            }
        }
    }
}
