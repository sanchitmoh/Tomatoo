package com.tomato.support;

import com.tomato.common.Clock;
import com.tomato.fleet.LocationStore;
import com.tomato.tracking.EtaCalculator;
import com.tomato.tracking.TrackBus;
import com.tomato.tracking.TrackEvent;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Deterministic delay classifier implementing all 9 rules from Section 10.
 * Pure classify(facts) method is separated so unit tests exercise every rule directly.
 */
@Service
public class DelayClassifier {

    public static final int LATE_ACTIVE_MINUTES = 45;
    public static final int LATE_ETA_SLIP_MINUTES = 10;

    private final JdbcTemplate jdbc;
    private final StringRedisTemplate redis;
    private final TrackBus trackBus;
    private final Clock clock;

    public DelayClassifier(JdbcTemplate jdbc, StringRedisTemplate redis, TrackBus trackBus, Clock clock) {
        this.jdbc = jdbc;
        this.redis = redis;
        this.trackBus = trackBus;
        this.clock = clock;
    }

    public DelayResult classifyOrder(UUID orderId) {
        return loadFacts(orderId).map(DelayClassifier::classify).orElse(null);
    }

    public static DelayResult classify(OrderFacts f) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        evidence.put("status", f.status());
        evidence.put("payment_status", f.paymentStatus());

        long activeMinutes = minutesBetween(f.createdAt(), f.now());
        evidence.put("active_minutes", activeMinutes);

        boolean etaSlipped = f.firstEtaSeconds() != null && f.currentEtaSeconds() != null
                && (f.currentEtaSeconds() - f.firstEtaSeconds()) > LATE_ETA_SLIP_MINUTES * 60;
        boolean isTerminal = "DELIVERED".equals(f.status()) || "CANCELLED".equals(f.status());
        boolean late = !isTerminal && (activeMinutes > LATE_ACTIVE_MINUTES || etaSlipped);

        List<DelayReason> tripped = new ArrayList<>();

        if ("PLACED".equals(f.status()) && !"PAID".equals(f.paymentStatus()) && activeMinutes > 5) {
            tripped.add(DelayReason.PAYMENT_PENDING);
            evidence.put("unpaid_minutes", activeMinutes);
        }

        if ("PLACED".equals(f.status()) && "PAID".equals(f.paymentStatus())) {
            long paidWaitMin = f.paidAt() != null ? minutesBetween(f.paidAt(), f.now()) : activeMinutes;
            if (paidWaitMin > 5) {
                tripped.add(DelayReason.RESTAURANT_SLOW_ACCEPT);
                evidence.put("waiting_for_accept_minutes", paidWaitMin);
            }
        }

        if ("ACCEPTED".equals(f.status()) && f.acceptedAt() != null) {
            long prepMin = minutesBetween(f.acceptedAt(), f.now());
            evidence.put("prep_minutes", prepMin);
            if (prepMin > 25) {
                tripped.add(DelayReason.RESTAURANT_SLOW_PREP);
            }
        }

        if ("READY".equals(f.status()) && f.riderId() == null) {
            long readyWaitMin = f.readyAt() != null ? minutesBetween(f.readyAt(), f.now()) : 0;
            evidence.put("ready_unassigned_minutes", readyWaitMin);
            evidence.put("dispatch_attempts", f.dispatchAttempts());
            evidence.put("total_offers", f.totalOffers());
            if (f.dispatchAttempts() > 3 && f.totalOffers() == 0) {
                tripped.add(DelayReason.NO_RIDER_AVAILABLE);
            }
        }

        if (f.declinedOrExpiredOffers() >= 3) {
            evidence.put("declined_or_expired_offers", f.declinedOrExpiredOffers());
            tripped.add(DelayReason.RIDER_DECLINING);
        }

        if ("READY".equals(f.status()) && f.riderId() != null && f.assignedAt() != null) {
            long pickupWaitMin = minutesBetween(f.assignedAt(), f.now());
            evidence.put("waiting_for_pickup_minutes", pickupWaitMin);
            if (pickupWaitMin > 12) {
                tripped.add(DelayReason.RIDER_SLOW_TO_PICKUP);
            }
        }

        if (f.riderId() != null && ("READY".equals(f.status()) || "PICKED_UP".equals(f.status()))
                && f.secondsSinceLastPing() != null && f.secondsSinceLastPing() > 60) {
            evidence.put("seconds_since_last_ping", f.secondsSinceLastPing());
            tripped.add(DelayReason.RIDER_OFFLINE);
        }

        if ("PICKED_UP".equals(f.status()) && f.pickedUpAt() != null && f.firstTransitSeconds() != null && f.firstTransitSeconds() > 0) {
            long transitSec = Math.max(0, Duration.between(f.pickedUpAt(), f.now()).toSeconds());
            evidence.put("transit_minutes", transitSec / 60);
            if (transitSec > f.firstTransitSeconds() * 1.5) {
                tripped.add(DelayReason.TRANSIT_DELAY);
            }
        }

        int minutesOver = 0;
        if (activeMinutes > LATE_ACTIVE_MINUTES) {
            minutesOver = (int) (activeMinutes - LATE_ACTIVE_MINUTES);
        } else if (etaSlipped) {
            minutesOver = (f.currentEtaSeconds() - f.firstEtaSeconds()) / 60 - LATE_ETA_SLIP_MINUTES;
        }

        if (!late && tripped.isEmpty()) {
            return DelayResult.onTime(evidence);
        }

        if (tripped.isEmpty()) {
            return new DelayResult(true, DelayReason.UNKNOWN, List.of(), evidence, Math.max(1, minutesOver));
        }

        DelayReason primary = tripped.getFirst();
        List<DelayReason> contributing = tripped.size() > 1
                ? List.copyOf(tripped.subList(1, tripped.size()))
                : List.of();
        return new DelayResult(true, primary, contributing, evidence, Math.max(0, minutesOver));
    }

    public Optional<OrderFacts> loadFacts(UUID orderId) {
        Instant now = clock.now();
        var rows = jdbc.query(
                """
                SELECT status, payment_status, rider_id, pickup_lat, pickup_lng, drop_lat, drop_lng,
                       created_at, accepted_at, ready_at, assigned_at, picked_up_at, first_eta_seconds
                FROM orders WHERE id = ?""",
                (rs, i) -> new Object[]{
                        rs.getString("status"),
                        rs.getString("payment_status"),
                        rs.getObject("rider_id", UUID.class),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng"),
                        rs.getDouble("drop_lat"),
                        rs.getDouble("drop_lng"),
                        toInstant(rs.getTimestamp("created_at")),
                        toInstant(rs.getTimestamp("accepted_at")),
                        toInstant(rs.getTimestamp("ready_at")),
                        toInstant(rs.getTimestamp("assigned_at")),
                        toInstant(rs.getTimestamp("picked_up_at")),
                        rs.getObject("first_eta_seconds", Integer.class)
                },
                orderId
        );
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Object[] r = rows.getFirst();
        String status = (String) r[0];
        String paymentStatus = (String) r[1];
        UUID riderId = (UUID) r[2];
        double pickupLat = (double) r[3];
        double pickupLng = (double) r[4];
        double dropLat = (double) r[5];
        double dropLng = (double) r[6];
        Instant createdAt = (Instant) r[7];
        Instant acceptedAt = (Instant) r[8];
        Instant readyAt = (Instant) r[9];
        Instant assignedAt = (Instant) r[10];
        Instant pickedUpAt = (Instant) r[11];
        Integer firstEtaSeconds = (Integer) r[12];
        Integer currentEtaSeconds = trackBus.lastEvent(orderId)
                .map(TrackEvent::etaSeconds)
                .orElse(null);

        Instant paidAt = jdbc.query(
                "SELECT at FROM order_events WHERE order_id = ? AND type = 'PAYMENT_PAID' ORDER BY id DESC LIMIT 1",
                (rs, i) -> rs.getTimestamp("at").toInstant(),
                orderId
        ).stream().findFirst().orElse(null);

        Integer dispatchAttempts = jdbc.queryForObject(
                "SELECT COALESCE(MAX(attempt), 0) FROM dispatch_jobs WHERE order_id = ?",
                Integer.class, orderId
        );
        Integer totalOffers = jdbc.queryForObject(
                "SELECT count(*) FROM offers WHERE order_id = ?",
                Integer.class, orderId
        );
        Integer declinedOrExpired = jdbc.queryForObject(
                "SELECT count(*) FROM offers WHERE order_id = ? AND status IN ('DECLINED', 'EXPIRED')",
                Integer.class, orderId
        );

        Long secondsSinceLastPing = null;
        if (riderId != null) {
            Double score = redis.opsForZSet().score(LocationStore.SEEN_KEY, riderId.toString());
            if (score != null) {
                secondsSinceLastPing = Math.max(0L, (now.toEpochMilli() - score.longValue()) / 1000L);
            }
        }

        double directMeters = EtaCalculator.haversineMeters(pickupLat, pickupLng, dropLat, dropLng);
        int firstTransitSec = (int) Math.round(1.35 * directMeters / 5.0);

        return Optional.of(new OrderFacts(
                orderId,
                status,
                paymentStatus,
                riderId,
                createdAt,
                paidAt,
                acceptedAt,
                readyAt,
                assignedAt,
                pickedUpAt,
                now,
                dispatchAttempts != null ? dispatchAttempts : 0,
                totalOffers != null ? totalOffers : 0,
                declinedOrExpired != null ? declinedOrExpired : 0,
                secondsSinceLastPing,
                firstEtaSeconds,
                currentEtaSeconds,
                firstTransitSec
        ));
    }

    private static long minutesBetween(Instant start, Instant end) {
        if (start == null || end == null) return 0;
        return Math.max(0L, Duration.between(start, end).toMinutes());
    }

    private static Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }

    public record OrderFacts(
            UUID orderId,
            String status,
            String paymentStatus,
            UUID riderId,
            Instant createdAt,
            Instant paidAt,
            Instant acceptedAt,
            Instant readyAt,
            Instant assignedAt,
            Instant pickedUpAt,
            Instant now,
            int dispatchAttempts,
            int totalOffers,
            int declinedOrExpiredOffers,
            Long secondsSinceLastPing,
            Integer firstEtaSeconds,
            Integer currentEtaSeconds,
            Integer firstTransitSeconds
    ) {}
}
