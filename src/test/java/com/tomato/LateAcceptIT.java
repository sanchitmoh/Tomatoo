package com.tomato;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.ErrorCode;
import com.tomato.common.JwtService;
import com.tomato.common.Role;
import com.tomato.common.TomatoException;
import com.tomato.dispatch.OfferService;
import com.tomato.fleet.LocationStore;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static com.tomato.Phase3TestFixtures.insertOnlineRider;
import static com.tomato.Phase3TestFixtures.insertPaidReadyOrder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@TestPropertySource(properties = "tomato.dispatch.schedulers-enabled=false")
class LateAcceptIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired LocationStore locationStore;
    @Autowired OfferService offerService;
    @Autowired JwtService jwt;

    @Test
    void rejectsExpiredOfferEvenWithSweeperStopped() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0760, 72.8777);
        UUID orderId = insertPaidReadyOrder(jdbc, customer.id(), restaurant.id(), 19.0760, 72.8777);
        UUID offerId = UUID.randomUUID();

        jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", riderId);
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'PENDING', now() - interval '5 seconds')""",
                offerId, orderId, riderId);

        assertThatThrownBy(() -> offerService.accept(riderId, offerId, new AuthenticatedActor(riderId, Role.RIDER)))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.OFFER_EXPIRED);

        // Offer stays PENDING (sweeper didn't run), order stays unassigned.
        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id = ?", String.class, offerId)).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT rider_id FROM orders WHERE id = ?", UUID.class, orderId)).isNull();
    }
}
