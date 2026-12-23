package com.tomato.dispatch;

import com.tomato.common.Clock;
import com.tomato.fleet.LocationStore;
import com.tomato.fleet.OfflineSweeper;
import com.tomato.tracking.EtaCalculator;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
public class CandidateFinder {

    public static final int GEO_COUNT_LIMIT = 100;
    public static final double RESERVED_PENALTY_METERS = 800.0;
    public static final double BATCH_BONUS_METERS = 600.0;
    public static final double BATCH_PICKUP_MAX_METERS = 400.0;
    public static final double BATCH_DROP_MAX_METERS = 1_500.0;
    public static final long COOLDOWN_SECONDS = 120L;

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final Clock clock;

    public CandidateFinder(StringRedisTemplate redis, JdbcTemplate jdbc, Clock clock) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.clock = clock;
    }

    /**
     * Widening radius depends on how long the order has been waiting since ready_at,
     * NOT on dispatch_jobs.attempt (so re-queued jobs after expiry keep widening).
     */
    public static int radiusMetersFor(Duration sinceReady) {
        return radiusMetersFor(sinceReady, false);
    }

    public static int radiusMetersFor(Duration sinceReady, boolean surge) {
        long seconds = Math.max(0, sinceReady.toSeconds());
        if (surge) {
            // Widen one step earlier during surge
            return seconds <= 20 ? 5_000 : 8_000;
        }
        if (seconds <= 20) return 3_000;
        if (seconds <= 60) return 5_000;
        return 8_000;
    }

    public static double rankScore(double distanceMeters, int reserved) {
        return rankScore(distanceMeters, reserved, false, false);
    }

    public static double rankScore(double distanceMeters, int reserved, boolean surge, boolean batchMatch) {
        double penalty = surge ? 0.0 : (RESERVED_PENALTY_METERS * reserved);
        double bonus = batchMatch ? BATCH_BONUS_METERS : 0.0;
        return distanceMeters + penalty - bonus;
    }

    public List<Candidate> findCandidates(UUID orderId, double pickupLat, double pickupLng, Instant readyAt) {
        Instant now = clock.now();
        boolean surge = isSurgeMode();
        int radiusMeters = radiusMetersFor(Duration.between(readyAt, now), surge);

        GeoResults<RedisGeoCommands.GeoLocation<String>> geoResults = redis.opsForGeo().radius(
                LocationStore.GEO_KEY,
                new Circle(new Point(pickupLng, pickupLat), new Distance(radiusMeters, RedisGeoCommands.DistanceUnit.METERS)),
                RedisGeoCommands.GeoRadiusCommandArgs.newGeoRadiusArgs()
                        .includeDistance()
                        .sortAscending()
                        .limit(GEO_COUNT_LIMIT)
        );
        if (geoResults == null || geoResults.getContent().isEmpty()) {
            return List.of();
        }

        long seenCutoffMs = now.toEpochMilli() - OfflineSweeper.OFFLINE_CUTOFF_MS;
        Map<UUID, Double> distanceByRider = new HashMap<>();
        List<UUID> candidateIds = new ArrayList<>();

        for (GeoResult<RedisGeoCommands.GeoLocation<String>> result : geoResults.getContent()) {
            String riderIdRaw = result.getContent().getName();
            Double lastSeen = redis.opsForZSet().score(LocationStore.SEEN_KEY, riderIdRaw);
            if (lastSeen == null || lastSeen < seenCutoffMs) {
                continue;
            }
            try {
                UUID riderId = UUID.fromString(riderIdRaw);
                distanceByRider.put(riderId, result.getDistance().getValue());
                candidateIds.add(riderId);
            } catch (IllegalArgumentException ignored) {
                // Skip invalid member
            }
        }
        if (candidateIds.isEmpty()) {
            return List.of();
        }

        // Exclude riders offered this order within the last 2 minutes (cooldown).
        Set<UUID> cooledDown = new HashSet<>(jdbc.query(
                """
                SELECT rider_id FROM offers
                WHERE order_id = ? AND created_at > now() - interval '120 seconds'""",
                (rs, i) -> rs.getObject("rider_id", UUID.class),
                orderId
        ));

        // Load target drop coords for batching eligibility check.
        double[] targetDrop = jdbc.query(
                "SELECT drop_lat, drop_lng FROM orders WHERE id = ?",
                (rs, i) -> new double[]{rs.getDouble("drop_lat"), rs.getDouble("drop_lng")},
                orderId
        ).stream().findFirst().orElse(null);

        // Load active orders carried by candidate riders for -600 m batching bonus.
        Set<UUID> batchMatched = findBatchMatchedRiders(candidateIds, pickupLat, pickupLng, targetDrop);

        // Load capacity & reserved in a single query.
        String placeholders = String.join(",", candidateIds.stream().map(id -> "?").toList());
        List<Candidate> ranked = new ArrayList<>();
        jdbc.query(
                "SELECT id, capacity, reserved FROM riders WHERE id IN (" + placeholders + ")",
                (rs) -> {
                    UUID id = rs.getObject("id", UUID.class);
                    if (cooledDown.contains(id)) return;
                    int capacity = rs.getInt("capacity");
                    int reserved = rs.getInt("reserved");
                    if (reserved >= capacity) return;
                    double dist = distanceByRider.getOrDefault(id, 0.0);
                    double score = rankScore(dist, reserved, surge, batchMatched.contains(id));
                    ranked.add(new Candidate(id, (int) Math.round(dist), score));
                },
                candidateIds.toArray()
        );

        ranked.sort(Comparator.comparingDouble(Candidate::score));
        return ranked;
    }

    private boolean isSurgeMode() {
        Long queuedReady = jdbc.queryForObject(
                "SELECT count(*) FROM orders WHERE status = 'READY' AND rider_id IS NULL", Long.class);
        Long idleRiders = jdbc.queryForObject(
                "SELECT count(*) FROM riders WHERE reserved = 0", Long.class);
        long q = queuedReady != null ? queuedReady : 0L;
        long idle = idleRiders != null ? idleRiders : 0L;
        return q > idle && q > 0;
    }

    private Set<UUID> findBatchMatchedRiders(List<UUID> candidateIds, double pickupLat, double pickupLng, double[] targetDrop) {
        if (targetDrop == null || candidateIds.isEmpty()) {
            return Set.of();
        }
        String placeholders = String.join(",", candidateIds.stream().map(id -> "?").toList());
        Set<UUID> matched = new HashSet<>();
        jdbc.query(
                """
                SELECT rider_id, pickup_lat, pickup_lng, drop_lat, drop_lng
                FROM orders
                WHERE status IN ('READY', 'PICKED_UP') AND rider_id IN (""" + placeholders + ")",
                (rs) -> {
                    UUID riderId = rs.getObject("rider_id", UUID.class);
                    double pDist = EtaCalculator.haversineMeters(pickupLat, pickupLng,
                            rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng"));
                    double dDist = EtaCalculator.haversineMeters(targetDrop[0], targetDrop[1],
                            rs.getDouble("drop_lat"), rs.getDouble("drop_lng"));
                    if (pDist <= BATCH_PICKUP_MAX_METERS && dDist <= BATCH_DROP_MAX_METERS) {
                        matched.add(riderId);
                    }
                },
                candidateIds.toArray()
        );
        return matched;
    }

    public record Candidate(UUID riderId, int distanceMeters, double score) {}
}
