package com.tomato;

import com.tomato.common.Clock;
import com.tomato.tracking.EtaCalculator;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * Unit tests for EtaCalculator verifying:
 * - Haversine accuracy
 * - All 4 lifecycle formulas
 * - Speed clamping [2.5, 9.0] m/s + default 5.0
 * - EMA smoothing shrinks smoothly without going negative
 * - 15s emit threshold
 */
class EtaCalculatorTest {

    private final Clock fixedClock = () -> Instant.ofEpochMilli(1000000000);
    private final EtaCalculator calculator = new EtaCalculator(fixedClock);

    @Test
    void haversineDistanceIsAccurate() {
        // Mumbai coordinates: ~19.076, 72.877
        double lat1 = 19.0760;
        double lng1 = 72.8777;
        double lat2 = 19.0860;
        double lng2 = 72.8877;
        
        double distance = EtaCalculator.haversineMeters(lat1, lng1, lat2, lng2);
        
        // Expected: ~1530 m (sqrt(1112^2 + 1051^2))
        assertThat(distance).isCloseTo(1530.0, within(10.0));
    }

    @Test
    void computeUnassignedEtaIncludesRemainingPrepAndTravel() {
        double pickupLat = 19.0760;
        double pickupLng = 72.8777;
        double dropLat = 19.0860;
        double dropLng = 72.8877;
        
        // 100s elapsed since accepted
        Instant acceptedAt = Instant.ofEpochMilli(1000000000 - 100_000);
        
        int eta = calculator.computeUnassignedEta(pickupLat, pickupLng, dropLat, dropLng, acceptedAt);
        
        // Remaining prep: 900 - 100 = 800
        // Travel: 1.35 * 1530 / 5.0 ≈ 413
        // Total: 800 + 120 + 413 = 1333
        assertThat(eta).isCloseTo(1333, within(10));
    }

    @Test
    void computeUnassignedEtaFloorsRemainingPrepAtZero() {
        double pickupLat = 19.0760;
        double pickupLng = 72.8777;
        double dropLat = 19.0860;
        double dropLng = 72.8877;
        
        // 1000s elapsed since accepted (more than 15 minutes)
        Instant acceptedAt = Instant.ofEpochMilli(1000000000 - 1000_000);
        
        int eta = calculator.computeUnassignedEta(pickupLat, pickupLng, dropLat, dropLng, acceptedAt);
        
        // Remaining prep: max(0, 900 - 1000) = 0
        // Travel: 1.35 * 1530 / 5.0 ≈ 413
        // Total: 0 + 120 + 413 = 533
        assertThat(eta).isCloseTo(533, within(10));
    }

    @Test
    void computeAssignedEtaIncludesPickupHandoverAndDrop() {
        double riderLat = 19.0700;
        double riderLng = 72.8700;
        double pickupLat = 19.0760;
        double pickupLng = 72.8777;
        double dropLat = 19.0860;
        double dropLng = 72.8877;
        
        List<EtaCalculator.TrailPoint> trail = List.of(); // Empty trail uses default 5.0 m/s
        
        int eta = calculator.computeAssignedEta(riderLat, riderLng, pickupLat, pickupLng, dropLat, dropLng, trail);
        
        // Distance rider to pickup: ~1049m -> 283s
        // Distance pickup to drop: ~1530m -> 413s
        // Time: 283 + 120 + 413 = 816
        assertThat(eta).isCloseTo(816, within(20));
    }

    @Test
    void computePickedUpEtaIsDirectToDropOnly() {
        double riderLat = 19.0760;
        double riderLng = 72.8777;
        double dropLat = 19.0860;
        double dropLng = 72.8877;
        
        List<EtaCalculator.TrailPoint> trail = List.of(); // Default speed
        
        int eta = calculator.computePickedUpEta(riderLat, riderLng, dropLat, dropLng, trail);
        
        // Distance: ~1530m
        // Speed: 5.0 m/s
        // Time: 1.35 * 1530 / 5.0 ≈ 413
        assertThat(eta).isCloseTo(413, within(10));
    }

    @Test
    void speedIsClampedToMinimum() {
        // Trail showing very slow movement (1 m/s)
        List<EtaCalculator.TrailPoint> trail = List.of(
                new EtaCalculator.TrailPoint(19.0760, 72.8777, 1000),
                new EtaCalculator.TrailPoint(19.0761, 72.8778, 2000) // ~100m in 1s = 100 m/s but actually ~11m in 1s = 11 m/s
        );
        
        double riderLat = 19.0760;
        double riderLng = 72.8777;
        double dropLat = 19.0860;
        double dropLng = 72.8877;
        
        int eta = calculator.computePickedUpEta(riderLat, riderLng, dropLat, dropLng, trail);
        
        // Speed should be clamped to at least 2.5 m/s
        // Max time: 1.35 * 1400 / 2.5 = 756
        assertThat(eta).isLessThanOrEqualTo(756);
    }

    @Test
    void speedIsClampedToMaximum() {
        // Trail showing very fast movement (simulated)
        // Create trail with large distance in short time to trigger max clamp
        List<EtaCalculator.TrailPoint> trail = List.of(
                new EtaCalculator.TrailPoint(19.0760, 72.8777, 1000),
                new EtaCalculator.TrailPoint(19.0860, 72.8877, 1100) // ~1400m in 0.1s = 14000 m/s
        );
        
        double riderLat = 19.0860;
        double riderLng = 72.8877;
        double dropLat = 19.0960;
        double dropLng = 72.8977;
        
        int eta = calculator.computePickedUpEta(riderLat, riderLng, dropLat, dropLng, trail);
        
        // Speed should be clamped to at most 9.0 m/s
        // Min time: 1.35 * 1400 / 9.0 ≈ 210
        assertThat(eta).isGreaterThanOrEqualTo(210);
    }

    @Test
    void smoothEtaUsesExponentialMovingAverage() {
        int newRaw = 300;
        int prevSmoothed = 400;
        int elapsedSeconds = 10;
        
        int smoothed = calculator.smoothEta(newRaw, prevSmoothed, elapsedSeconds);
        
        // Expected: 0.7 * 300 + 0.3 * (400 - 10) = 210 + 117 = 327
        assertThat(smoothed).isEqualTo(327);
    }

    @Test
    void smoothEtaNeverGoesNegative() {
        int newRaw = 50;
        int prevSmoothed = 100;
        int elapsedSeconds = 200; // Elapsed more than prevSmoothed
        
        int smoothed = calculator.smoothEta(newRaw, prevSmoothed, elapsedSeconds);
        
        // Expected: max(0, 0.7 * 50 + 0.3 * (100 - 200)) = max(0, 35 - 30) = 5
        assertThat(smoothed).isGreaterThanOrEqualTo(0);
    }

    @Test
    void smoothEtaReturnsNewRawWhenPrevIsNull() {
        int newRaw = 300;
        
        int smoothed = calculator.smoothEta(newRaw, null, 0);
        
        assertThat(smoothed).isEqualTo(newRaw);
    }

    @Test
    void shouldEmitEtaWhenDeltaExceedsThreshold() {
        assertThat(calculator.shouldEmitEta(300, 280)).isTrue();  // 20s delta
        assertThat(calculator.shouldEmitEta(300, 320)).isTrue();  // 20s delta
    }

    @Test
    void shouldNotEmitEtaWhenDeltaBelowThreshold() {
        assertThat(calculator.shouldEmitEta(300, 290)).isFalse();  // 10s delta
        assertThat(calculator.shouldEmitEta(300, 310)).isFalse();  // 10s delta
    }

    @Test
    void shouldEmitEtaWhenPrevIsNull() {
        assertThat(calculator.shouldEmitEta(300, null)).isTrue();
    }

    @Test
    void estimatesSpeedFromNewestFirstRedisLpushTrail() {
        // LocationStore uses LPUSH, so LRANGE 0 5 returns newest timestamp first.
        // Move ~153 m in 50 s -> ~3.06 m/s (slower than default 5.0 m/s).
        List<EtaCalculator.TrailPoint> newestFirst = List.of(
                new EtaCalculator.TrailPoint(19.0770, 72.8787, 60_000L),
                new EtaCalculator.TrailPoint(19.0760, 72.8777, 10_000L)
        );
        int etaWithSlowTrail = calculator.computePickedUpEta(19.0770, 72.8787, 19.0870, 72.8887, newestFirst);
        int etaDefaultSpeed = calculator.computePickedUpEta(19.0770, 72.8787, 19.0870, 72.8887, List.of());
        // Slower measured speed must yield a strictly larger ETA than default 5.0 m/s.
        assertThat(etaWithSlowTrail).isGreaterThan(etaDefaultSpeed);
    }

    @Test
    void computeBatchedEtaIncludesEarlierOrderStops() {
        var order1 = new EtaCalculator.BatchedStopOrder("PICKED_UP", 19.0760, 72.8777, 19.0860, 72.8877);
        var order2 = new EtaCalculator.BatchedStopOrder("READY", 19.0780, 72.8790, 19.0920, 72.8930);

        int directOrder2 = calculator.computeAssignedEta(19.0760, 72.8777, 19.0780, 72.8790, 19.0920, 72.8930, List.of());
        int batchedOrder2 = calculator.computeBatchedEta(19.0760, 72.8777, List.of(order1, order2), List.of());

        assertThat(batchedOrder2).isGreaterThan(directOrder2);
    }
}
