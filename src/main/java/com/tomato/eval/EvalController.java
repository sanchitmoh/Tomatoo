package com.tomato.eval;

import com.tomato.common.IdGenerator;
import com.tomato.common.JwtService;
import com.tomato.common.Role;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Creates actors and returns tokens for automated evaluation.
 * Riders are NOT marked online in Redis: a rider becomes online only after sending a ping.
 */
@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "tomato.eval.enabled", havingValue = "true")
public class EvalController {

    private static final double DEFAULT_LAT = 19.0760;
    private static final double DEFAULT_LNG = 72.8777;

    private final JdbcTemplate jdbc;
    private final JwtService jwtService;
    private final IdGenerator ids;

    public EvalController(JdbcTemplate jdbc, JwtService jwtService, IdGenerator ids) {
        this.jdbc = jdbc;
        this.jwtService = jwtService;
        this.ids = ids;
    }

    @PostMapping("/actors")
    @Transactional
    public EvalActorsResponse createActors(@RequestBody(required = false) EvalActorsRequest req) {
        EvalActorsRequest effective = req != null ? req : new EvalActorsRequest(1, 1, 1, 2, null);
        int nCustomers = clamp(effective.customers(), 0, 500, 1);
        int nRestaurants = clamp(effective.restaurants(), 0, 100, 1);
        int nRiders = clamp(effective.riders(), 0, 500, 1);
        int riderCapacity = clamp(effective.riderCapacity(), 1, 10, 2);

        double baseLat = effective.near() != null && effective.near().lat() != null ? effective.near().lat() : DEFAULT_LAT;
        double baseLng = effective.near() != null && effective.near().lng() != null ? effective.near().lng() : DEFAULT_LNG;

        List<ActorToken> customers = new ArrayList<>(nCustomers);
        for (int i = 0; i < nCustomers; i++) {
            UUID id = ids.newId();
            jdbc.update("INSERT INTO users (id, role, name) VALUES (?, ?, ?)", id, Role.CUSTOMER.value(), "eval-customer-" + i);
            customers.add(new ActorToken(id, jwtService.mint(id, Role.CUSTOMER), baseLat, baseLng, null));
        }

        List<ActorToken> restaurants = new ArrayList<>(nRestaurants);
        for (int i = 0; i < nRestaurants; i++) {
            UUID id = ids.newId();
            double rLat = baseLat + (i * 0.0005);
            double rLng = baseLng + (i * 0.0005);
            String name = "eval-restaurant-" + i;
            jdbc.update("INSERT INTO users (id, role, name) VALUES (?, ?, ?)", id, Role.RESTAURANT.value(), name);
            jdbc.update("INSERT INTO restaurants (id, name, lat, lng) VALUES (?, ?, ?, ?)", id, name, rLat, rLng);
            restaurants.add(new ActorToken(id, jwtService.mint(id, Role.RESTAURANT), rLat, rLng, null));
        }

        List<ActorToken> riders = new ArrayList<>(nRiders);
        for (int i = 0; i < nRiders; i++) {
            UUID id = ids.newId();
            jdbc.update("INSERT INTO users (id, role, name) VALUES (?, ?, ?)", id, Role.RIDER.value(), "eval-rider-" + i);
            jdbc.update("INSERT INTO riders (id, capacity, reserved) VALUES (?, ?, 0)", id, riderCapacity);
            riders.add(new ActorToken(id, jwtService.mint(id, Role.RIDER), null, null, riderCapacity));
        }

        UUID adminId = ids.newId();
        jdbc.update("INSERT INTO users (id, role, name) VALUES (?, ?, ?)", adminId, Role.ADMIN.value(), "eval-admin");
        ActorToken admin = new ActorToken(adminId, jwtService.mint(adminId, Role.ADMIN), null, null, null);

        return new EvalActorsResponse(customers, restaurants, riders, admin);
    }

    private int clamp(Integer value, int min, int max, int defaultValue) {
        if (value == null) return defaultValue;
        return Math.max(min, Math.min(max, value));
    }

    public record Near(Double lat, Double lng) {}

    public record EvalActorsRequest(
            Integer customers,
            Integer restaurants,
            Integer riders,
            Integer riderCapacity,
            Near near
    ) {}

    public record ActorToken(UUID id, String token, Double lat, Double lng, Integer capacity) {}

    public record EvalActorsResponse(
            List<ActorToken> customers,
            List<ActorToken> restaurants,
            List<ActorToken> riders,
            ActorToken admin
    ) {}
}
