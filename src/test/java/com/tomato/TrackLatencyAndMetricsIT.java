package com.tomato;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.tracking.SseRegistry;
import com.tomato.tracking.TrackBus;
import com.tomato.tracking.TrackEvent;
import com.tomato.IntegrationTestBase;
import com.tomato.common.AuthenticatedActor;
import com.tomato.common.JwtService;
import com.tomato.common.Role;
import com.tomato.fleet.LocationService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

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
 * - Ping-to-SSE lag < 1s (typically < 50ms)
 * - Metrics in /actuator/prometheus
 */
class TrackLatencyAndMetricsIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired LocationService locationService;
    @Autowired TrackBus trackBus;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper objectMapper;
    @Autowired TestRestTemplate rest;
    @Autowired com.tomato.fleet.LocationStore locationStore;

    @Test
    void pingToSseLagUnderOneSecond() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = createReadyOrder(customer.id(), restaurant.id());
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0750, 72.8770);

        // Assign rider with matching ACCEPTED offer so slot_drift stays 0
        jdbc.update("UPDATE orders SET rider_id = ?, assigned_at = now() WHERE id = ?", riderId, orderId);
        jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", riderId);
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'ACCEPTED', now() + interval '30 seconds')""",
                UUID.randomUUID(), orderId, riderId);
        redis.opsForSet().add("rider:" + riderId + ":orders", orderId.toString(), "-");

        // Record time before ping
        long beforePing = System.currentTimeMillis();
        
        // Send ping
        locationService.ingestPing(riderId, 19.0755, 72.8775, beforePing, 
                new AuthenticatedActor(riderId, Role.RIDER));

        // Wait for event to appear in track:last
        await().atMost(2, SECONDS).untilAsserted(() -> {
            String lastJson = redis.opsForValue().get("track:last:" + orderId);
            assertThat(lastJson).isNotNull();
            
            TrackEvent event = objectMapper.readValue(lastJson, TrackEvent.class);
            long eventTime = event.emittedAtMs();
            long lag = eventTime - beforePing;
            
            // Lag should be under 1000ms (typically under 50ms)
            assertThat(lag).isLessThan(1000);
        });
    }

    @Test
    void metricsAppearInPrometheus() {
        var admin = Phase2TestFixtures.createAdmin(jdbc, jwt);
        var headers = new org.springframework.http.HttpHeaders();
        headers.setBearerAuth(admin.token());
        String prometheusText = rest.exchange(
                "/actuator/prometheus",
                org.springframework.http.HttpMethod.GET,
                new org.springframework.http.HttpEntity<>(headers),
                String.class
        ).getBody();
        assertThat(prometheusText).isNotNull();
        
        // Check for expected metrics
        assertThat(prometheusText).contains("sse_connections");
    }

    @Test
    void multiplePingsShowConsistentLowLatency() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = createReadyOrder(customer.id(), restaurant.id());
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0750, 72.8770);

        // Assign rider with matching ACCEPTED offer so slot_drift stays 0
        jdbc.update("UPDATE orders SET rider_id = ?, assigned_at = now() WHERE id = ?", riderId, orderId);
        jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", riderId);
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'ACCEPTED', now() + interval '30 seconds')""",
                UUID.randomUUID(), orderId, riderId);
        redis.opsForSet().add("rider:" + riderId + ":orders", orderId.toString(), "-");

        int pingCount = 10;
        long maxLag = 0;
        
        for (int i = 0; i < pingCount; i++) {
            long beforePing = System.currentTimeMillis();
            
            locationService.ingestPing(riderId, 19.0755 + i * 0.0001, 72.8775 + i * 0.0001, beforePing, 
                    new AuthenticatedActor(riderId, Role.RIDER));

            Thread.sleep(100); // Small delay between pings
            
            String lastJson = redis.opsForValue().get("track:last:" + orderId);
            if (lastJson != null) {
                TrackEvent event = objectMapper.readValue(lastJson, TrackEvent.class);
                long lag = event.emittedAtMs() - beforePing;
                maxLag = Math.max(maxLag, lag);
            }
        }
        
        // Max lag across all pings should be under 1 second
        assertThat(maxLag).isLessThan(1000);
    }

    private UUID createReadyOrder(UUID customerId, UUID restaurantId) {
        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, accepted_at, ready_at)
                VALUES (?, ?, ?, 'READY', 'PAID', 20000, 19.0760, 72.8777, 19.0860, 72.8877, 
                        now() - interval '5 minutes', now())""",
                orderId, customerId, restaurantId);
        return orderId;
    }
}
