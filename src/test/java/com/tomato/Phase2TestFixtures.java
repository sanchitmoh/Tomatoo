package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.common.Role;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

final class Phase2TestFixtures {

    static final String WEBHOOK_SECRET = "whsec_test_only_not_prod";

    private Phase2TestFixtures() {}

    static Actor createCustomer(JdbcTemplate jdbc, JwtService jwt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, role, name) VALUES (?, 'customer', 'cust')", id);
        return new Actor(id, jwt.mint(id, Role.CUSTOMER));
    }

    static Actor createRestaurant(JdbcTemplate jdbc, JwtService jwt, double lat, double lng) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, role, name) VALUES (?, 'restaurant', 'rest')", id);
        jdbc.update("INSERT INTO restaurants (id, name, lat, lng) VALUES (?, 'Spice Kitchen', ?, ?)", id, lat, lng);
        return new Actor(id, jwt.mint(id, Role.RESTAURANT));
    }

    static Actor createRider(JdbcTemplate jdbc, JwtService jwt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, role, name) VALUES (?, 'rider', 'rider')", id);
        jdbc.update("INSERT INTO riders (id, capacity, reserved) VALUES (?, 2, 0)", id);
        return new Actor(id, jwt.mint(id, Role.RIDER));
    }

    static Actor createAdmin(JdbcTemplate jdbc, JwtService jwt) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, role, name) VALUES (?, 'admin', 'admin')", id);
        return new Actor(id, jwt.mint(id, Role.ADMIN));
    }

    static String orderBody(UUID restaurantId, int qty, long unitPrice) {
        return """
                {"restaurant_id":"%s","items":[{"name":"Biryani","qty":%d,"price":%d}],"delivery":{"lat":19.082,"lng":72.882}}"""
                .formatted(restaurantId, qty, unitPrice);
    }

    static String sign(String secret, long ts, String rawJson) {
        try {
            byte[] payload = (ts + "." + rawJson).getBytes(StandardCharsets.UTF_8);
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return "t=" + ts + ",v1=" + HexFormat.of().formatHex(mac.doFinal(payload));
        } catch (Exception ex) {
            throw new RuntimeException(ex);
        }
    }

    static String signNow(String rawJson) {
        return sign(WEBHOOK_SECRET, Instant.now().getEpochSecond(), rawJson);
    }

    record Actor(UUID id, String token) {}
}
