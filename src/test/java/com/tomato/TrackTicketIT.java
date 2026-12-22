package com.tomato;

import com.tomato.IntegrationTestBase;
import com.tomato.common.JwtService;
import com.tomato.common.Role;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Map;
import java.util.UUID;

import com.tomato.Phase2TestFixtures;

import static com.tomato.Phase2TestFixtures.createCustomer;
import static com.tomato.Phase2TestFixtures.createRestaurant;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test verifying:
 * - Owner/admin gets ticket
 * - Foreign customer 404
 * - Ticket works once
 * - Reuse/wrong-order returns 401
 */
class TrackTicketIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    @Test
    void ownerCustomerGetsTicketAndCanUseItOnce() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = createOrder(customer.id(), restaurant.id());

        // Get ticket
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(customer.token());
        ResponseEntity<Map> ticketResp = rest.exchange(
                "/api/orders/" + orderId + "/track-ticket",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Map.class
        );
        assertThat(ticketResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ticketResp.getBody()).containsKeys("ticket", "expires_in_seconds");
        String ticket = (String) ticketResp.getBody().get("ticket");
        assertThat((Integer) ticketResp.getBody().get("expires_in_seconds")).isEqualTo(60);

        // Use ticket once - should work (SSE stream opens with 200; close promptly since SSE is unbounded)
        String port = rest.getRootUri().split(":")[2];
        var conn = (java.net.HttpURLConnection) new java.net.URL(
                "http://localhost:" + port + "/api/orders/" + orderId + "/track?ticket=" + ticket).openConnection();
        conn.setRequestMethod("GET");
        conn.setRequestProperty("Accept", "text/event-stream");
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        try {
            assertThat(conn.getResponseCode()).isEqualTo(200);
        } finally {
            conn.disconnect();
        }

        // Try to reuse same ticket - should fail
        ResponseEntity<String> reuseResp = rest.getForEntity(
                "/api/orders/" + orderId + "/track?ticket=" + ticket,
                String.class
        );
        assertThat(reuseResp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(reuseResp.getBody()).contains("UNAUTHENTICATED");
    }

    @Test
    void foreignCustomerGets404() {
        var customer1 = createCustomer(jdbc, jwt);
        var customer2 = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = createOrder(customer1.id(), restaurant.id());

        // Customer2 tries to get ticket for customer1's order
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(customer2.token());
        ResponseEntity<String> ticketResp = rest.exchange(
                "/api/orders/" + orderId + "/track-ticket",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                String.class
        );
        assertThat(ticketResp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(ticketResp.getBody()).contains("NOT_FOUND");
    }

    @Test
    void ticketForWrongOrderReturns401() throws Exception {
        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId1 = createOrder(customer.id(), restaurant.id());
        UUID orderId2 = createOrder(customer.id(), restaurant.id());

        // Get ticket for order1
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(customer.token());
        ResponseEntity<Map> ticketResp = rest.exchange(
                "/api/orders/" + orderId1 + "/track-ticket",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Map.class
        );
        String ticket = (String) ticketResp.getBody().get("ticket");

        // Try to use ticket for order2
        String port = rest.getRootUri().split(":")[2];
        var conn = (java.net.HttpURLConnection) new java.net.URL(
                "http://localhost:" + port + "/api/orders/" + orderId2 + "/track?ticket=" + ticket).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(3000);
        conn.setReadTimeout(3000);
        try {
            assertThat(conn.getResponseCode()).isEqualTo(401);
        } finally {
            conn.disconnect();
        }
    }

    @Test
    void adminGetsTicket() {
        UUID adminId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, role, name, email) VALUES (?, 'admin', 'Admin', ?)",
                adminId, "admin-" + UUID.randomUUID() + "@test.com");
        String adminToken = jwt.mint(adminId, Role.ADMIN);

        var customer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0760, 72.8777);
        UUID orderId = createOrder(customer.id(), restaurant.id());

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(adminToken);
        ResponseEntity<Map> ticketResp = rest.exchange(
                "/api/orders/" + orderId + "/track-ticket",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Map.class
        );
        assertThat(ticketResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(ticketResp.getBody()).containsKey("ticket");
    }

    private UUID createOrder(UUID customerId, UUID restaurantId) {
        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng)
                VALUES (?, ?, ?, 'PLACED', 'PENDING', 20000, 19.0760, 72.8777, 19.0860, 72.8877)""",
                orderId, customerId, restaurantId);
        return orderId;
    }
}
