package com.tomato;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.tracking.TrackBus;
import com.tomato.tracking.TrackEvent;
import com.tomato.IntegrationTestBase;
import com.tomato.common.AuthenticatedActor;
import com.tomato.common.JwtService;
import com.tomato.common.Role;
import com.tomato.fleet.LocationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Set;
import java.util.UUID;

import com.tomato.Phase2TestFixtures;
import com.tomato.Phase3TestFixtures;

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static com.tomato.Phase3TestFixtures.insertOnlineRider;
import static com.tomato.Phase3TestFixtures.insertOnlineRider;
import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static java.util.concurrent.TimeUnit.SECONDS;

/**
 * Integration test verifying:
 * - Stale order left in rider:{id}:orders whose track:last is DELIVERED is skipped and removed on next ping
 */
class SelfHealingPingIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired LocationService locationService;
    @Autowired TrackBus trackBus;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper objectMapper;
    @Autowired com.tomato.fleet.LocationStore locationStore;

    @Test
    void staleDeliveredOrderIsSkippedAndRemovedOnPing() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0760, 72.8777);
        UUID orderId = createDeliveredOrder(customer.id(), restaurant.id(), riderId);

        // Artificially add order to rider's active set (simulating a rebuild that raced with delivery)
        redis.opsForSet().add("rider:" + riderId + ":orders", orderId.toString(), "-");
        
        // Publish DELIVERED event to track:last
        trackBus.publishStatus(orderId, "DELIVERED", riderId);
        
        // Verify order is in active set
        Set<String> beforePing = redis.opsForSet().members("rider:" + riderId + ":orders");
        assertThat(beforePing).contains(orderId.toString());

        // Send ping - should trigger self-healing
        Set<UUID> activeOrders = locationService.ingestPing(riderId, 19.0765, 72.8780, null, 
                new AuthenticatedActor(riderId, Role.RIDER));

        // Order should be removed from active set
        await().atMost(2, SECONDS).untilAsserted(() -> {
            Set<String> afterPing = redis.opsForSet().members("rider:" + riderId + ":orders");
            assertThat(afterPing).doesNotContain(orderId.toString());
        });
        
        // Active orders returned should not include delivered order
        assertThat(activeOrders).doesNotContain(orderId);
    }

    @Test
    void staleCancelledOrderIsSkippedAndRemovedOnPing() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0760, 72.8777);
        UUID orderId = createCancelledOrder(customer.id(), restaurant.id(), riderId);

        // Artificially add order to rider's active set
        redis.opsForSet().add("rider:" + riderId + ":orders", orderId.toString(), "-");
        
        // Publish CANCELLED event to track:last
        trackBus.publishStatus(orderId, "CANCELLED", riderId);
        
        // Send ping - should trigger self-healing
        Set<UUID> activeOrders = locationService.ingestPing(riderId, 19.0765, 72.8780, null, 
                new AuthenticatedActor(riderId, Role.RIDER));

        // Order should be removed
        await().atMost(2, SECONDS).untilAsserted(() -> {
            Set<String> afterPing = redis.opsForSet().members("rider:" + riderId + ":orders");
            assertThat(afterPing).doesNotContain(orderId.toString());
        });
        
        assertThat(activeOrders).doesNotContain(orderId);
    }

    @Test
    void activeOrderIsNotRemovedOnPing() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0760, 72.8777);
        UUID orderId = createPickedUpOrder(customer.id(), restaurant.id(), riderId);

        // Add order to rider's active set
        redis.opsForSet().add("rider:" + riderId + ":orders", orderId.toString(), "-");
        
        // Publish PICKED_UP event to track:last
        trackBus.publishStatus(orderId, "PICKED_UP", riderId);

        // Send ping
        Set<UUID> activeOrders = locationService.ingestPing(riderId, 19.0765, 72.8780, null, 
                new AuthenticatedActor(riderId, Role.RIDER));

        // Order should still be in active set
        Set<String> afterPing = redis.opsForSet().members("rider:" + riderId + ":orders");
        assertThat(afterPing).contains(orderId.toString());
        assertThat(activeOrders).contains(orderId);
    }

    private UUID createDeliveredOrder(UUID customerId, UUID restaurantId, UUID riderId) {
        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, rider_id, 
                                    accepted_at, ready_at, assigned_at, picked_up_at, delivered_at)
                VALUES (?, ?, ?, 'DELIVERED', 'PAID', 20000, 19.0760, 72.8777, 19.0860, 72.8877, ?, 
                        now() - interval '30 minutes', now() - interval '20 minutes', 
                        now() - interval '15 minutes', now() - interval '10 minutes', now())""",
                orderId, customerId, restaurantId, riderId);
        return orderId;
    }

    private UUID createCancelledOrder(UUID customerId, UUID restaurantId, UUID riderId) {
        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, rider_id, 
                                    accepted_at, ready_at, assigned_at, cancelled_by)
                VALUES (?, ?, ?, 'CANCELLED', 'REFUND_PENDING', 20000, 19.0760, 72.8777, 19.0860, 72.8877, ?, 
                        now() - interval '30 minutes', now() - interval '20 minutes', 
                        now() - interval '15 minutes', 'admin:test')""",
                orderId, customerId, restaurantId, riderId);
        return orderId;
    }

    private UUID createPickedUpOrder(UUID customerId, UUID restaurantId, UUID riderId) {
        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, rider_id, 
                                    accepted_at, ready_at, assigned_at, picked_up_at)
                VALUES (?, ?, ?, 'PICKED_UP', 'PAID', 20000, 19.0760, 72.8777, 19.0860, 72.8877, ?, 
                        now() - interval '20 minutes', now() - interval '10 minutes', 
                        now() - interval '5 minutes', now())""",
                orderId, customerId, restaurantId, riderId);
        return orderId;
    }
}
