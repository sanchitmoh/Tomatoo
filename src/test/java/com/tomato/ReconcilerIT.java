package com.tomato;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.JwtService;
import com.tomato.common.Role;
import com.tomato.dispatch.OfferService;
import com.tomato.dispatch.SlotReconciler;
import com.tomato.fleet.LocationStore;
import com.tomato.ordering.OrderStateMachine;
import com.tomato.ordering.OrderStatus;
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

@TestPropertySource(properties = "tomato.dispatch.schedulers-enabled=false")
class ReconcilerIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired LocationStore locationStore;
    @Autowired OfferService offerService;
    @Autowired OrderStateMachine stateMachine;
    @Autowired SlotReconciler reconciler;
    @Autowired JwtService jwt;

    @Test
    void completedOffersDoNotCountAsLiveSlotsAndDriftIsAutoCorrected() {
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
        stateMachine.transition(orderId, OrderStatus.PICKED_UP, null, riderActor);
        stateMachine.transition(orderId, OrderStatus.DELIVERED, null, riderActor);

        assertThat(jdbc.queryForObject("SELECT status FROM offers WHERE id = ?", String.class, offerId)).isEqualTo("COMPLETED");
        assertThat(jdbc.queryForObject("SELECT reserved FROM riders WHERE id = ?", Integer.class, riderId)).isZero();
        assertThat(reconciler.reconcile()).isZero();

        // Inject artificial drift and verify reconciler fixes it back to 0.
        jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", riderId);
        assertThat(reconciler.reconcile()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT reserved FROM riders WHERE id = ?", Integer.class, riderId)).isZero();
    }
}
