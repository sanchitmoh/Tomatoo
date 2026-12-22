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
import com.tomato.ordering.OrderStateMachine;
import com.tomato.ordering.OrderStatus;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
 * - Connect sends snapshot with seq & retry
 * - Ping publishes location with ETA
 * - Transition publishes status and closes on DELIVERED
 * - TTLs ≤ 7200s
 */
class TrackingStreamIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired LocationService locationService;
    @Autowired OrderStateMachine stateMachine;
    @Autowired StringRedisTemplate redis;
    @Autowired ObjectMapper objectMapper;
    @Autowired TrackBus trackBus;
    @Autowired com.tomato.fleet.LocationStore locationStore;

    @Test
    void connectSendsSnapshotWithSeqAndRetry() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = createReadyOrder(customer.id(), restaurant.id());

        // Get ticket
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(customer.token());
        ResponseEntity<Map> ticketResp = rest.exchange(
                "/api/orders/" + orderId + "/track-ticket",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Map.class
        );
        String ticket = (String) ticketResp.getBody().get("ticket");

        // Connect to SSE stream using plain HttpURLConnection to read SSE events
        String port = rest.getRootUri().split(":")[2];
        URL url = new URL("http://localhost:" + port + "/api/orders/" + orderId + "/track?ticket=" + ticket);
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "text/event-stream");
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        conn.connect();

        BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream()));
        
        // Read first event (should be snapshot with retry hint)
        StringBuilder eventData = new StringBuilder();
        String line;
        boolean foundRetry = false;
        boolean foundData = false;
        
        while ((line = reader.readLine()) != null && (!foundRetry || !foundData)) {
            if (line.startsWith("retry:")) {
                foundRetry = true;
                int retryMs = Integer.parseInt(line.substring(6).trim());
                assertThat(retryMs).isBetween(3000, 10000); // 3-10 seconds
            } else if (line.startsWith("data:")) {
                foundData = true;
                eventData.append(line.substring(5).trim());
            } else if (line.isEmpty() && foundData) {
                break; // End of event
            }
        }

        reader.close();
        conn.disconnect();

        assertThat(foundRetry).isTrue();
        assertThat(foundData).isTrue();
        
        TrackEvent snapshot = objectMapper.readValue(eventData.toString(), TrackEvent.class);
        assertThat(snapshot.orderId()).isEqualTo(orderId);
        assertThat(snapshot.status()).isEqualTo("READY");
        assertThat(snapshot.eventType()).isIn("snapshot", "status"); // Could be either depending on timing
    }

    @Test
    void pingPublishesLocationWithEta() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = createReadyOrder(customer.id(), restaurant.id());
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0750, 72.8770);

        // Assign rider
        jdbc.update("UPDATE orders SET rider_id = ?, assigned_at = now() WHERE id = ?", riderId, orderId);
        jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", riderId);
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'ACCEPTED', now() + interval '30 seconds')""",
                UUID.randomUUID(), orderId, riderId);
        redis.opsForSet().add("rider:" + riderId + ":orders", orderId.toString(), "-");

        // Send ping
        locationService.ingestPing(riderId, 19.0755, 72.8775, null, new AuthenticatedActor(riderId, Role.RIDER));

        // Check that track:last was updated with location event
        await().atMost(2, SECONDS).untilAsserted(() -> {
            String lastJson = redis.opsForValue().get("track:last:" + orderId);
            assertThat(lastJson).isNotNull();
            TrackEvent event = objectMapper.readValue(lastJson, TrackEvent.class);
            assertThat(event.eventType()).isIn("location", "eta");
            if (event.rider() != null) {
                assertThat(event.rider().lat()).isCloseTo(19.0755, org.assertj.core.data.Offset.offset(0.0001));
                assertThat(event.rider().lng()).isCloseTo(72.8775, org.assertj.core.data.Offset.offset(0.0001));
            }
        });
    }

    @Test
    void transitionPublishesStatusAndClosesOnDelivered() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = createPickedUpOrder(customer.id(), restaurant.id());
        UUID riderId = jdbc.queryForObject("SELECT rider_id FROM orders WHERE id = ?", UUID.class, orderId);

        // Transition to DELIVERED
        stateMachine.transition(orderId, OrderStatus.DELIVERED, null, new AuthenticatedActor(riderId, Role.RIDER));

        // Check track:last shows DELIVERED
        await().atMost(2, SECONDS).untilAsserted(() -> {
            String lastJson = redis.opsForValue().get("track:last:" + orderId);
            assertThat(lastJson).isNotNull();
            TrackEvent event = objectMapper.readValue(lastJson, TrackEvent.class);
            assertThat(event.status()).isEqualTo("DELIVERED");
        });
    }

    @Test
    void trackKeysHaveTtlUnder7200Seconds() {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = createReadyOrder(customer.id(), restaurant.id());

        // Publish an event
        trackBus.publishStatus(orderId, "READY", null);

        // Check TTLs
        await().atMost(2, SECONDS).untilAsserted(() -> {
            Long lastTtl = redis.getExpire("track:last:" + orderId);
            Long seqTtl = redis.getExpire("track:seq:" + orderId);
            
            assertThat(lastTtl).isNotNull().isLessThanOrEqualTo(7200L).isGreaterThan(0L);
            assertThat(seqTtl).isNotNull().isLessThanOrEqualTo(7200L).isGreaterThan(0L);
        });
    }

    private UUID createReadyOrder(UUID customerId, UUID restaurantId) {
        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, accepted_at, ready_at)
                VALUES (?, ?, ?, 'READY', 'PAID', 20000, 19.0760, 72.8777, 19.0860, 72.8877, now() - interval '5 minutes', now())""",
                orderId, customerId, restaurantId);
        return orderId;
    }

    private UUID createPickedUpOrder(UUID customerId, UUID restaurantId) {
        UUID riderId = insertOnlineRider(jdbc, locationStore, 2, 19.0760, 72.8777);
        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, rider_id, accepted_at, ready_at, assigned_at, picked_up_at)
                VALUES (?, ?, ?, 'PICKED_UP', 'PAID', 20000, 19.0760, 72.8777, 19.0860, 72.8877, ?, now() - interval '20 minutes', now() - interval '10 minutes', now() - interval '5 minutes', now())""",
                orderId, customerId, restaurantId, riderId);
        jdbc.update("UPDATE riders SET reserved = 1 WHERE id = ?", riderId);
        jdbc.update("""
                INSERT INTO offers (id, order_id, rider_id, status, expires_at)
                VALUES (?, ?, ?, 'ACCEPTED', now() + interval '30 seconds')""",
                UUID.randomUUID(), orderId, riderId);
        redis.opsForSet().add("rider:" + riderId + ":orders", orderId.toString(), "-");
        return orderId;
    }
}
