package com.tomato.support;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.Clock;
import com.tomato.common.ErrorCode;
import com.tomato.common.Role;
import com.tomato.common.TomatoException;
import com.tomato.fleet.LocationStore;
import com.tomato.tracking.TrackBus;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Five read-only tools scoped strictly to the authenticated caller.
 * customer_id is injected server-side from the JWT; foreign order IDs always return 404.
 */
@Component
public class SupportTools {

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final TrackBus trackBus;
    private final DelayClassifier classifier;
    private final Clock clock;

    public SupportTools(JdbcTemplate jdbc,
                        StringRedisTemplate redis,
                        TrackBus trackBus,
                        DelayClassifier classifier,
                        Clock clock) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.trackBus = trackBus;
        this.classifier = classifier;
        this.clock = clock;
    }

    public Map<String, Object> getOrder(UUID orderId, AuthenticatedActor actor) {
        assertCanAccess(orderId, actor);
        var rows = jdbc.query(
                """
                SELECT o.id, o.status, o.payment_status, o.total, o.rider_id,
                       o.created_at, o.accepted_at, o.ready_at, o.assigned_at, o.picked_up_at, o.delivered_at,
                       r.name AS restaurant_name
                FROM orders o
                JOIN restaurants r ON r.id = o.restaurant_id
                WHERE o.id = ?""",
                (rs, i) -> {
                    Map<String, Object> map = new LinkedHashMap<>();
                    map.put("order_id", rs.getObject("id", UUID.class).toString());
                    map.put("status", rs.getString("status"));
                    map.put("payment_status", rs.getString("payment_status"));
                    map.put("total", rs.getLong("total"));
                    map.put("restaurant_name", rs.getString("restaurant_name"));
                    UUID riderId = rs.getObject("rider_id", UUID.class);
                    map.put("rider_assigned", riderId != null);
                    map.put("created_at", iso(rs.getTimestamp("created_at")));
                    map.put("accepted_at", iso(rs.getTimestamp("accepted_at")));
                    map.put("ready_at", iso(rs.getTimestamp("ready_at")));
                    map.put("assigned_at", iso(rs.getTimestamp("assigned_at")));
                    map.put("picked_up_at", iso(rs.getTimestamp("picked_up_at")));
                    map.put("delivered_at", iso(rs.getTimestamp("delivered_at")));
                    return map;
                },
                orderId
        );
        if (rows.isEmpty()) {
            throw new TomatoException(ErrorCode.NOT_FOUND, "Order not found");
        }
        Map<String, Object> result = rows.getFirst();
        List<Map<String, Object>> history = jdbc.query(
                "SELECT type, at FROM order_events WHERE order_id = ? ORDER BY id",
                (rs, i) -> Map.<String, Object>of("type", rs.getString("type"), "at", iso(rs.getTimestamp("at"))),
                orderId
        );
        result.put("history", history);
        return result;
    }

    public Map<String, Object> getRiderProgress(UUID orderId, AuthenticatedActor actor) {
        assertCanAccess(orderId, actor);
        UUID riderId = jdbc.queryForObject("SELECT rider_id FROM orders WHERE id = ?", UUID.class, orderId);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("rider_assigned", riderId != null);
        if (riderId != null) {
            Double score = redis.opsForZSet().score(LocationStore.SEEN_KEY, riderId.toString());
            if (score != null) {
                long secs = Math.max(0L, (clock.now().toEpochMilli() - score.longValue()) / 1000L);
                map.put("seconds_since_last_ping", secs);
            }
        }
        trackBus.lastEvent(orderId).ifPresent(ev -> {
            if (ev.etaSeconds() != null) {
                map.put("eta_seconds", ev.etaSeconds());
                map.put("eta_minutes", Math.round(ev.etaSeconds() / 60.0));
            }
            if (ev.etaConfidence() != null) {
                map.put("eta_confidence", ev.etaConfidence());
            }
        });
        return map;
    }

    public Map<String, Object> getDispatchHistory(UUID orderId, AuthenticatedActor actor) {
        assertCanAccess(orderId, actor);
        Integer totalOffers = jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id = ?", Integer.class, orderId);
        Integer declined = jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id = ? AND status = 'DECLINED'", Integer.class, orderId);
        Integer expired = jdbc.queryForObject("SELECT count(*) FROM offers WHERE order_id = ? AND status = 'EXPIRED'", Integer.class, orderId);
        Timestamp readyAt = jdbc.queryForObject("SELECT ready_at FROM orders WHERE id = ?", Timestamp.class, orderId);
        long minutesSinceReady = readyAt != null
                ? Math.max(0L, Duration.between(readyAt.toInstant(), clock.now()).toMinutes())
                : 0L;

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("offers_made", totalOffers != null ? totalOffers : 0);
        map.put("offers_declined", declined != null ? declined : 0);
        map.put("offers_expired", expired != null ? expired : 0);
        map.put("minutes_since_ready", minutesSinceReady);
        return map;
    }

    public DelayResult classifyDelay(UUID orderId, AuthenticatedActor actor) {
        assertCanAccess(orderId, actor);
        return classifier.classifyOrder(orderId);
    }

    public List<Map<String, Object>> listMyOrders(AuthenticatedActor actor) {
        if (actor.role() == Role.ADMIN) {
            return jdbc.query(
                    "SELECT id, status, payment_status, created_at FROM orders WHERE status NOT IN ('DELIVERED','CANCELLED') ORDER BY created_at DESC LIMIT 20",
                    (rs, i) -> Map.of(
                            "order_id", rs.getObject("id", UUID.class).toString(),
                            "status", rs.getString("status"),
                            "payment_status", rs.getString("payment_status"),
                            "created_at", iso(rs.getTimestamp("created_at"))
                    )
            );
        }
        return jdbc.query(
                "SELECT id, status, payment_status, created_at FROM orders WHERE customer_id = ? AND status NOT IN ('DELIVERED','CANCELLED') ORDER BY created_at DESC LIMIT 20",
                (rs, i) -> Map.of(
                        "order_id", rs.getObject("id", UUID.class).toString(),
                        "status", rs.getString("status"),
                        "payment_status", rs.getString("payment_status"),
                        "created_at", iso(rs.getTimestamp("created_at"))
                ),
                actor.id()
        );
    }

    private void assertCanAccess(UUID orderId, AuthenticatedActor actor) {
        var owners = jdbc.query(
                "SELECT customer_id FROM orders WHERE id = ?",
                (rs, i) -> rs.getObject("customer_id", UUID.class),
                orderId
        );
        if (owners.isEmpty()) {
            throw new TomatoException(ErrorCode.NOT_FOUND, "Order not found");
        }
        if (actor.role() != Role.ADMIN && !actor.id().equals(owners.getFirst())) {
            throw new TomatoException(ErrorCode.NOT_FOUND, "Order not found");
        }
    }

    private static String iso(Timestamp ts) {
        return ts != null ? ts.toInstant().toString() : "";
    }
}
