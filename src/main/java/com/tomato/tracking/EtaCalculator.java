package com.tomato.tracking;

import com.tomato.common.Clock;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * ETA calculator per Section 9 of HLD.
 * <p>
 * Formula:
 * - Assigned, not picked up: 1.35 * d(rider, pickup) / v + 120 + 1.35 * d(pickup, drop) / v
 * - PICKED_UP: 1.35 * d(rider, drop) / v
 * - Unassigned: max(0, 900 - elapsed_since_accepted) + 120 + 1.35 * d(pickup, drop) / 5.0
 * - DELIVERED/CANCELLED: 0
 * <p>
 * Speed v: average over last ≤ 6 trail points, clamped [2.5, 9.0] m/s, default 5.0 m/s.
 * Smoothed: max(0, 0.7 * newEta + 0.3 * (prevEta - elapsed)).
 * Emit eta event only when delta ≥ 15 s.
 */
@Component
public class EtaCalculator {

    private static final double DETOUR_FACTOR = 1.35;
    private static final double MIN_SPEED_MS = 2.5;
    private static final double MAX_SPEED_MS = 9.0;
    private static final double DEFAULT_SPEED_MS = 5.0;
    private static final double EMA_NEW_WEIGHT = 0.7;
    private static final double EMA_OLD_WEIGHT = 0.3;
    private static final int HANDOVER_SECONDS = 120;
    private static final int EMIT_THRESHOLD_SECONDS = 15;

    private final Clock clock;

    public EtaCalculator(Clock clock) {
        this.clock = clock;
    }

    /**
     * Compute ETA for unassigned order (before dispatch completes).
     */
    public int computeUnassignedEta(double pickupLat, double pickupLng, double dropLat, double dropLng, Instant acceptedAt) {
        long elapsedSinceAccepted = acceptedAt != null
                ? (clock.now().toEpochMilli() - acceptedAt.toEpochMilli()) / 1000
                : 0;
        int remainingPrep = Math.max(0, 900 - (int) elapsedSinceAccepted);
        double dropDistance = haversineMeters(pickupLat, pickupLng, dropLat, dropLng);
        int travelSeconds = (int) (DETOUR_FACTOR * dropDistance / DEFAULT_SPEED_MS);
        return remainingPrep + HANDOVER_SECONDS + travelSeconds;
    }

    /**
     * Compute ETA for assigned order (rider en route to pickup).
     */
    public int computeAssignedEta(double riderLat, double riderLng, double pickupLat, double pickupLng,
                                   double dropLat, double dropLng, List<TrailPoint> trail) {
        double speed = estimateSpeed(trail);
        double toPickup = haversineMeters(riderLat, riderLng, pickupLat, pickupLng);
        double toDrop = haversineMeters(pickupLat, pickupLng, dropLat, dropLng);
        int pickupTravel = (int) (DETOUR_FACTOR * toPickup / speed);
        int dropTravel = (int) (DETOUR_FACTOR * toDrop / speed);
        return pickupTravel + HANDOVER_SECONDS + dropTravel;
    }

    /**
     * Compute ETA for picked-up order (rider en route to drop).
     */
    public int computePickedUpEta(double riderLat, double riderLng, double dropLat, double dropLng, List<TrailPoint> trail) {
        double speed = estimateSpeed(trail);
        double distance = haversineMeters(riderLat, riderLng, dropLat, dropLng);
        return (int) (DETOUR_FACTOR * distance / speed);
    }

    /**
     * Compute batched ETA for a later order when the rider carries multiple orders.
     * Visits stops in assigned_at order, including all remaining stops of earlier orders.
     */
    public int computeBatchedEta(double riderLat, double riderLng, List<BatchedStopOrder> orderedStops, List<TrailPoint> trail) {
        if (orderedStops == null || orderedStops.isEmpty()) {
            return 0;
        }
        double speed = estimateSpeed(trail);
        double curLat = riderLat;
        double curLng = riderLng;
        double totalSeconds = 0.0;

        for (BatchedStopOrder stop : orderedStops) {
            if (!"PICKED_UP".equals(stop.status())) {
                double toPickup = haversineMeters(curLat, curLng, stop.pickupLat(), stop.pickupLng());
                totalSeconds += (DETOUR_FACTOR * toPickup / speed) + HANDOVER_SECONDS;
                curLat = stop.pickupLat();
                curLng = stop.pickupLng();
            }
            double toDrop = haversineMeters(curLat, curLng, stop.dropLat(), stop.dropLng());
            totalSeconds += DETOUR_FACTOR * toDrop / speed;
            curLat = stop.dropLat();
            curLng = stop.dropLng();
        }
        return (int) Math.round(totalSeconds);
    }

    public record BatchedStopOrder(
            String status,
            double pickupLat,
            double pickupLng,
            double dropLat,
            double dropLng
    ) {}

    /**
     * Smooth ETA with exponential moving average.
     * @param newRaw newly computed raw ETA
     * @param prevSmoothed previously smoothed ETA
     * @param elapsedSeconds time elapsed since prevSmoothed was computed
     * @return smoothed ETA, never negative
     */
    public int smoothEta(int newRaw, Integer prevSmoothed, int elapsedSeconds) {
        if (prevSmoothed == null) {
            return newRaw;
        }
        double aged = prevSmoothed - elapsedSeconds;
        double smoothed = EMA_NEW_WEIGHT * newRaw + EMA_OLD_WEIGHT * aged;
        return Math.max(0, (int) Math.round(smoothed));
    }

    /**
     * Check if ETA delta exceeds threshold for emitting an eta event.
     */
    public boolean shouldEmitEta(Integer newEta, Integer prevEta) {
        if (prevEta == null) {
            return true;
        }
        return Math.abs(newEta - prevEta) >= EMIT_THRESHOLD_SECONDS;
    }

    /**
     * Estimate speed from trail (last ≤ 6 points), clamped [2.5, 9.0] m/s, default 5.0 m/s.
     */
    private double estimateSpeed(List<TrailPoint> trail) {
        if (trail == null || trail.size() < 2) {
            return DEFAULT_SPEED_MS;
        }
        double totalDistance = 0.0;
        long totalTime = 0L;
        for (int i = 1; i < trail.size(); i++) {
            TrailPoint prev = trail.get(i - 1);
            TrailPoint curr = trail.get(i);
            double dist = haversineMeters(prev.lat(), prev.lng(), curr.lat(), curr.lng());
            // LocationStore uses LPUSH so LRANGE returns newest-first (decreasing ts).
            long time = Math.abs(curr.ts() - prev.ts());
            if (time > 0) {
                totalDistance += dist;
                totalTime += time;
            }
        }
        if (totalTime == 0) {
            return DEFAULT_SPEED_MS;
        }
        double speedMs = (totalDistance / totalTime) * 1000.0; // convert ms to seconds
        return Math.max(MIN_SPEED_MS, Math.min(MAX_SPEED_MS, speedMs));
    }

    /**
     * Haversine distance in meters.
     */
    public static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double R = 6371000.0; // Earth radius in meters
        double phi1 = Math.toRadians(lat1);
        double phi2 = Math.toRadians(lat2);
        double deltaPhi = Math.toRadians(lat2 - lat1);
        double deltaLambda = Math.toRadians(lng2 - lng1);

        double a = Math.sin(deltaPhi / 2) * Math.sin(deltaPhi / 2) +
                Math.cos(phi1) * Math.cos(phi2) *
                        Math.sin(deltaLambda / 2) * Math.sin(deltaLambda / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));

        return R * c;
    }

    public record TrailPoint(double lat, double lng, long ts) {}
}
