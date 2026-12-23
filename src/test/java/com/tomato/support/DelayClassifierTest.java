package com.tomato.support;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class DelayClassifierTest {

    private final Instant now = Instant.parse("2026-12-22T12:00:00Z");

    @Test
    void healthyOrderIsOnTime() {
        var result = DelayClassifier.classify(baseFacts("ACCEPTED", "PAID", 10));
        assertThat(result.late()).isFalse();
        assertThat(result.primary()).isNull();
    }

    @Test
    void detectsPaymentPending() {
        var f = new DelayClassifier.OrderFacts(UUID.randomUUID(), "PLACED", "PENDING", null,
                now.minusSeconds(7 * 60), null, null, null, null, null, now, 0, 0, 0, null, null, null, 300);
        var result = DelayClassifier.classify(f);
        assertThat(result.late()).isTrue();
        assertThat(result.primary()).isEqualTo(DelayReason.PAYMENT_PENDING);
    }

    @Test
    void detectsRestaurantSlowAccept() {
        var f = new DelayClassifier.OrderFacts(UUID.randomUUID(), "PLACED", "PAID", null,
                now.minusSeconds(10 * 60), now.minusSeconds(7 * 60), null, null, null, null, now, 0, 0, 0, null, null, null, 300);
        var result = DelayClassifier.classify(f);
        assertThat(result.primary()).isEqualTo(DelayReason.RESTAURANT_SLOW_ACCEPT);
    }

    @Test
    void detectsRestaurantSlowPrep() {
        var f = new DelayClassifier.OrderFacts(UUID.randomUUID(), "ACCEPTED", "PAID", null,
                now.minusSeconds(35 * 60), now.minusSeconds(34 * 60), now.minusSeconds(28 * 60), null, null, null, now, 0, 0, 0, null, null, null, 300);
        var result = DelayClassifier.classify(f);
        assertThat(result.primary()).isEqualTo(DelayReason.RESTAURANT_SLOW_PREP);
    }

    @Test
    void detectsNoRiderAvailable() {
        var f = new DelayClassifier.OrderFacts(UUID.randomUUID(), "READY", "PAID", null,
                now.minusSeconds(30 * 60), now.minusSeconds(29 * 60), now.minusSeconds(28 * 60), now.minusSeconds(10 * 60), null, null, now, 4, 0, 0, null, null, null, 300);
        var result = DelayClassifier.classify(f);
        assertThat(result.primary()).isEqualTo(DelayReason.NO_RIDER_AVAILABLE);
    }

    @Test
    void detectsRiderDeclining() {
        var f = new DelayClassifier.OrderFacts(UUID.randomUUID(), "READY", "PAID", null,
                now.minusSeconds(30 * 60), now.minusSeconds(29 * 60), now.minusSeconds(28 * 60), now.minusSeconds(10 * 60), null, null, now, 3, 3, 3, null, null, null, 300);
        var result = DelayClassifier.classify(f);
        assertThat(result.primary()).isEqualTo(DelayReason.RIDER_DECLINING);
    }

    @Test
    void detectsRiderSlowToPickupAndOfflineAsContributing() {
        var f = new DelayClassifier.OrderFacts(UUID.randomUUID(), "READY", "PAID", UUID.randomUUID(),
                now.minusSeconds(40 * 60), now.minusSeconds(39 * 60), now.minusSeconds(38 * 60), now.minusSeconds(20 * 60),
                now.minusSeconds(15 * 60), null, now, 1, 1, 0, 120L, null, null, 300);
        var result = DelayClassifier.classify(f);
        assertThat(result.primary()).isEqualTo(DelayReason.RIDER_SLOW_TO_PICKUP);
        assertThat(result.contributing()).containsExactly(DelayReason.RIDER_OFFLINE);
    }

    @Test
    void detectsRiderOffline() {
        var f = new DelayClassifier.OrderFacts(UUID.randomUUID(), "PICKED_UP", "PAID", UUID.randomUUID(),
                now.minusSeconds(25 * 60), now.minusSeconds(24 * 60), now.minusSeconds(23 * 60), now.minusSeconds(15 * 60),
                now.minusSeconds(12 * 60), now.minusSeconds(5 * 60), now, 1, 1, 0, 90L, null, null, 600);
        var result = DelayClassifier.classify(f);
        assertThat(result.primary()).isEqualTo(DelayReason.RIDER_OFFLINE);
    }

    @Test
    void detectsTransitDelay() {
        var f = new DelayClassifier.OrderFacts(UUID.randomUUID(), "PICKED_UP", "PAID", UUID.randomUUID(),
                now.minusSeconds(40 * 60), now.minusSeconds(39 * 60), now.minusSeconds(38 * 60), now.minusSeconds(25 * 60),
                now.minusSeconds(22 * 60), now.minusSeconds(16 * 60), now, 1, 1, 0, 5L, null, null, 600);
        var result = DelayClassifier.classify(f);
        assertThat(result.primary()).isEqualTo(DelayReason.TRANSIT_DELAY);
    }

    @Test
    void detectsUnknownWhenLateWithNoRuleTripped() {
        var f = baseFacts("ACCEPTED", "PAID", 50);
        var result = DelayClassifier.classify(f);
        assertThat(result.late()).isTrue();
        assertThat(result.primary()).isEqualTo(DelayReason.UNKNOWN);
        assertThat(result.minutesOver()).isEqualTo(5);
    }

    @Test
    void detectsLateWhenEtaSlipsOverTenMinutes() {
        var f = new DelayClassifier.OrderFacts(UUID.randomUUID(), "PICKED_UP", "PAID", UUID.randomUUID(),
                now.minusSeconds(20 * 60), now.minusSeconds(19 * 60), now.minusSeconds(18 * 60),
                now.minusSeconds(10 * 60), now.minusSeconds(8 * 60), now.minusSeconds(5 * 60),
                now, 1, 1, 0, 5L, 600, 1380, 600);
        var result = DelayClassifier.classify(f);
        assertThat(result.late()).isTrue();
        assertThat(result.minutesOver()).isEqualTo(3);
    }

    private DelayClassifier.OrderFacts baseFacts(String status, String paymentStatus, long activeMin) {
        return new DelayClassifier.OrderFacts(UUID.randomUUID(), status, paymentStatus, null,
                now.minusSeconds(activeMin * 60), now.minusSeconds(Math.max(0, activeMin - 1) * 60),
                now.minusSeconds(10 * 60), null, null, null, now, 0, 0, 0, null, null, null, 300);
    }
}
