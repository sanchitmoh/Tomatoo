package com.tomato;

import com.tomato.common.JwtService;
import com.tomato.common.Role;
import com.tomato.fleet.LocationStore;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.UUID;

final class Phase3TestFixtures {

    private Phase3TestFixtures() {}

    static UUID insertPaidReadyOrder(JdbcTemplate jdbc, UUID customerId, UUID restaurantId, double lat, double lng) {
        UUID orderId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                    pickup_lat, pickup_lng, drop_lat, drop_lng, accepted_at, ready_at)
                VALUES (?, ?, ?, 'READY', 'PAID', 20000, ?, ?, ?, ?, now() - interval '5 minutes', now())""",
                orderId, customerId, restaurantId, lat, lng, lat + 0.01, lng + 0.01);
        jdbc.update("INSERT INTO dispatch_jobs (order_id, status) VALUES (?, 'QUEUED')", orderId);
        return orderId;
    }

    static UUID insertOnlineRider(JdbcTemplate jdbc, LocationStore locationStore, int capacity, double lat, double lng) {
        UUID riderId = UUID.randomUUID();
        jdbc.update("INSERT INTO users (id, role, name) VALUES (?, 'rider', 'dispatch-rider')", riderId);
        jdbc.update("INSERT INTO riders (id, capacity, reserved) VALUES (?, ?, 0)", riderId, capacity);
        locationStore.recordPing(riderId, lat, lng, System.currentTimeMillis());
        return riderId;
    }

    static void clearRedis(StringRedisTemplate redis) {
        var connFactory = redis.getConnectionFactory();
        if (connFactory != null) {
            try (var conn = connFactory.getConnection()) {
                conn.serverCommands().flushDb();
            }
        }
    }

    static String riderToken(JwtService jwt, UUID riderId) {
        return jwt.mint(riderId, Role.RIDER);
    }
}
