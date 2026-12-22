package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.ordering.OrderView;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

import static com.tomato.Phase2TestFixtures.*;
import static org.assertj.core.api.Assertions.assertThat;

class OrderCreationIT extends IntegrationTestBase {

    @Autowired TestRestTemplate rest;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;

    @Test
    void createsOrderSnapshotsCoordsAndEnforcesPrivacy() {
        var customer = createCustomer(jdbc, jwt);
        var otherCustomer = createCustomer(jdbc, jwt);
        var restaurant = createRestaurant(jdbc, jwt, 19.0761, 72.8777);
        var admin = createAdmin(jdbc, jwt);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(customer.token());
        headers.set("Idempotency-Key", "create-" + UUID.randomUUID());

        ResponseEntity<OrderView> created = rest.postForEntity(
                "/api/orders",
                new HttpEntity<>(orderBody(restaurant.id(), 2, 15000), headers),
                OrderView.class
        );
        assertThat(created.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        OrderView order = created.getBody();
        assertThat(order).isNotNull();
        assertThat(order.total()).isEqualTo(30000L);
        assertThat(order.pickupLat()).isEqualTo(19.0761);
        assertThat(order.pickupLng()).isEqualTo(72.8777);
        assertThat(order.items()).hasSize(1);

        // Owner, restaurant, and admin can GET -> 200
        for (var actor : new Actor[]{customer, restaurant, admin}) {
            HttpHeaders h = new HttpHeaders();
            h.setBearerAuth(actor.token());
            assertThat(rest.exchange("/api/orders/" + order.id(), HttpMethod.GET, new HttpEntity<>(h), OrderView.class)
                    .getStatusCode()).isEqualTo(HttpStatus.OK);
        }

        // Foreign customer gets 404 (prevents ID probing)
        HttpHeaders foreign = new HttpHeaders();
        foreign.setBearerAuth(otherCustomer.token());
        assertThat(rest.exchange("/api/orders/" + order.id(), HttpMethod.GET, new HttpEntity<>(foreign), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);

        // Missing Idempotency-Key -> 400
        HttpHeaders noKey = new HttpHeaders();
        noKey.setContentType(MediaType.APPLICATION_JSON);
        noKey.setBearerAuth(customer.token());
        assertThat(rest.postForEntity("/api/orders", new HttpEntity<>(orderBody(restaurant.id(), 1, 10000), noKey), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        // Missing restaurant -> 404
        HttpHeaders badRest = new HttpHeaders();
        badRest.setContentType(MediaType.APPLICATION_JSON);
        badRest.setBearerAuth(customer.token());
        badRest.set("Idempotency-Key", "bad-rest-" + UUID.randomUUID());
        assertThat(rest.postForEntity("/api/orders", new HttpEntity<>(orderBody(UUID.randomUUID(), 1, 10000), badRest), String.class)
                .getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }
}
