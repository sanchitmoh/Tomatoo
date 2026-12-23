package com.tomato.fleet;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.Clock;
import com.tomato.common.ErrorCode;
import com.tomato.common.Role;
import com.tomato.common.TomatoException;
import com.tomato.common.TomatoMetrics;
import com.tomato.tracking.EtaCalculator;
import com.tomato.tracking.TrackBus;
import com.tomato.tracking.TrackEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

@Service
public class LocationService {

    private static final Logger log = LoggerFactory.getLogger(LocationService.class);
    private static final long MAX_FUTURE_SKEW_MS = 10_000L;

    private final LocationStore store;
    private final ActiveOrderIndex activeOrders;
    private final Clock clock;
    private final TomatoMetrics metrics;
    private final TrackBus trackBus;
    private final EtaCalculator etaCalculator;
    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;

    public LocationService(LocationStore store, ActiveOrderIndex activeOrders, Clock clock, TomatoMetrics metrics,
                           TrackBus trackBus, EtaCalculator etaCalculator, StringRedisTemplate redis, JdbcTemplate jdbc) {
        this.store = store;
        this.activeOrders = activeOrders;
        this.clock = clock;
        this.metrics = metrics;
        this.trackBus = trackBus;
        this.etaCalculator = etaCalculator;
        this.redis = redis;
        this.jdbc = jdbc;
    }

    public static void validatePing(double lat, double lng, Long tsMs, long nowMs) {
        if (!Double.isFinite(lat) || lat < -90.0 || lat > 90.0) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "lat must be between -90 and 90", Map.of("field", "lat"));
        }
        if (!Double.isFinite(lng) || lng < -180.0 || lng > 180.0) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "lng must be between -180 and 180", Map.of("field", "lng"));
        }
        if (tsMs != null && tsMs > nowMs + MAX_FUTURE_SKEW_MS) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "ts must not be more than 10 seconds in the future", Map.of("field", "ts"));
        }
    }

    public Set<UUID> ingestPing(UUID riderId, double lat, double lng, Long tsMs, AuthenticatedActor actor) {
        if (actor.role() != Role.RIDER || !actor.id().equals(riderId)) {
            throw new TomatoException(ErrorCode.FORBIDDEN, "Riders may only update their own location");
        }
        long nowMs = clock.now().toEpochMilli();
        validatePing(lat, lng, tsMs, nowMs);
        long effectiveTs = tsMs != null ? tsMs : nowMs;

        long start = System.nanoTime();
        try {
            Set<String> rawOrders = store.recordPing(riderId, lat, lng, effectiveTs);
            Set<UUID> resolvedOrders = activeOrders.resolveOrRebuild(riderId, rawOrders);
            
            // For each active order, compute ETA and publish location/eta events; drop stale terminal orders.
            Set<UUID> stillActive = new HashSet<>();
            for (UUID orderId : resolvedOrders) {
                try {
                    if (processOrderTracking(orderId, riderId, lat, lng, effectiveTs)) {
                        stillActive.add(orderId);
                    }
                } catch (Exception e) {
                    log.warn("Failed to process tracking for order {}: {}", orderId, e.getMessage());
                    stillActive.add(orderId);
                }
            }
            
            return stillActive;
        } finally {
            metrics.pingIngestTimer.record(java.time.Duration.ofNanos(System.nanoTime() - start));
        }
    }

    private boolean processOrderTracking(UUID orderId, UUID riderId, double lat, double lng, long ts) {
        // Self-healing: check last event for terminal status
        Optional<TrackEvent> lastEvent = trackBus.lastEvent(orderId);
        if (lastEvent.isPresent()) {
            String status = lastEvent.get().status();
            if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
                // Stale order in active-order set; remove and skip
                activeOrders.remove(riderId, orderId);
                return false;
            }
        }

        // Load order details
        var orderOpt = loadOrderDetails(orderId);
        if (orderOpt.isEmpty()) {
            activeOrders.remove(riderId, orderId);
            return false;
        }
        OrderDetails order = orderOpt.get();
        if ("DELIVERED".equals(order.status) || "CANCELLED".equals(order.status)) {
            activeOrders.remove(riderId, orderId);
            return false;
        }

        // Compute ETA based on lifecycle stage (including earlier batched stops in assigned_at order)
        Integer newEta = computeEta(orderId, order, riderId, lat, lng);

        // Persist first_eta_seconds once so DelayClassifier can detect > 10 min ETA slip.
        if (newEta != null && newEta > 0) {
            jdbc.update("UPDATE orders SET first_eta_seconds = COALESCE(first_eta_seconds, ?) WHERE id = ?", newEta, orderId);
        }
        
        // Smooth ETA if previous exists
        Integer smoothedEta = newEta;
        if (lastEvent.isPresent() && lastEvent.get().etaSeconds() != null) {
            int prevEta = lastEvent.get().etaSeconds();
            long elapsedSeconds = (ts - lastEvent.get().emittedAtMs()) / 1000;
            smoothedEta = etaCalculator.smoothEta(newEta, prevEta, (int) elapsedSeconds);
        }

        // Check if we should emit a separate eta event
        boolean emitEta = lastEvent.isEmpty() || etaCalculator.shouldEmitEta(smoothedEta, lastEvent.get().etaSeconds());

        // Publish location event (and eta event if threshold exceeded)
        trackBus.publishLocation(orderId, order.status, riderId, lat, lng, ts, smoothedEta, emitEta);
        return true;
    }

    private Integer computeEta(UUID orderId, OrderDetails order, UUID riderId, double riderLat, double riderLng) {
        List<EtaCalculator.TrailPoint> trail = loadTrail(riderId);

        if ("DELIVERED".equals(order.status) || "CANCELLED".equals(order.status)) {
            return 0;
        }

        // If rider holds multiple active orders, visit stops in assigned_at order up through this order.
        if (order.riderId != null && order.riderId.equals(riderId)
                && ("READY".equals(order.status) || "PICKED_UP".equals(order.status))) {
            List<Map.Entry<UUID, EtaCalculator.BatchedStopOrder>> active = jdbc.query(
                    """
                    SELECT id, status, pickup_lat, pickup_lng, drop_lat, drop_lng
                    FROM orders
                    WHERE rider_id = ? AND status IN ('READY', 'PICKED_UP')
                    ORDER BY assigned_at ASC NULLS LAST, created_at ASC""",
                    (rs, i) -> Map.entry(
                            rs.getObject("id", UUID.class),
                            new EtaCalculator.BatchedStopOrder(
                                    rs.getString("status"),
                                    rs.getDouble("pickup_lat"),
                                    rs.getDouble("pickup_lng"),
                                    rs.getDouble("drop_lat"),
                                    rs.getDouble("drop_lng")
                            )
                    ),
                    riderId
            );
            if (active.size() > 1) {
                List<EtaCalculator.BatchedStopOrder> sequence = new ArrayList<>();
                for (var entry : active) {
                    sequence.add(entry.getValue());
                    if (entry.getKey().equals(orderId)) {
                        return etaCalculator.computeBatchedEta(riderLat, riderLng, sequence, trail);
                    }
                }
            }
        }

        return switch (order.status) {
            case "PICKED_UP" -> etaCalculator.computePickedUpEta(riderLat, riderLng, order.dropLat, order.dropLng, trail);
            case "READY" -> {
                if (order.riderId != null && order.riderId.equals(riderId)) {
                    yield etaCalculator.computeAssignedEta(riderLat, riderLng, order.pickupLat, order.pickupLng,
                            order.dropLat, order.dropLng, trail);
                } else {
                    yield etaCalculator.computeUnassignedEta(order.pickupLat, order.pickupLng, order.dropLat, order.dropLng, order.acceptedAt);
                }
            }
            case "ACCEPTED" -> etaCalculator.computeUnassignedEta(order.pickupLat, order.pickupLng, order.dropLat, order.dropLng, order.acceptedAt);
            default -> null;
        };
    }

    private List<EtaCalculator.TrailPoint> loadTrail(UUID riderId) {
        String trailKey = LocationStore.trailKey(riderId);
        List<String> entries = redis.opsForList().range(trailKey, 0, 5);
        if (entries == null || entries.isEmpty()) {
            return List.of();
        }
        return entries.stream()
                .map(entry -> {
                    String[] parts = entry.split(",", 3);
                    if (parts.length != 3) return null;
                    try {
                        return new EtaCalculator.TrailPoint(
                                Double.parseDouble(parts[0]),
                                Double.parseDouble(parts[1]),
                                Long.parseLong(parts[2])
                        );
                    } catch (NumberFormatException e) {
                        return null;
                    }
                })
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
    }

    private Optional<OrderDetails> loadOrderDetails(UUID orderId) {
        var rows = jdbc.query(
                """
                SELECT status, rider_id, pickup_lat, pickup_lng, drop_lat, drop_lng, accepted_at
                FROM orders WHERE id = ?""",
                (rs, i) -> new OrderDetails(
                        rs.getString("status"),
                        rs.getObject("rider_id", UUID.class),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng"),
                        rs.getDouble("drop_lat"),
                        rs.getDouble("drop_lng"),
                        rs.getTimestamp("accepted_at") != null ? rs.getTimestamp("accepted_at").toInstant() : null
                ),
                orderId
        );
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    private record OrderDetails(String status, UUID riderId, double pickupLat, double pickupLng,
                                 double dropLat, double dropLng, Instant acceptedAt) {}
}
