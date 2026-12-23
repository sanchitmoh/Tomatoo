package com.tomato.support;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class GroundingVerifierTest {

    private final GroundingVerifier verifier = new GroundingVerifier();

    private Map<String, Object> sampleFacts() {
        return Map.of(
                "order", Map.of("status", "READY", "payment_status", "PAID"),
                "rider_progress", Map.of("eta_minutes", 12),
                "delay", new DelayResult(true, DelayReason.NO_RIDER_AVAILABLE, List.of(), Map.of("ready_unassigned_minutes", 8), 5)
        );
    }

    @Test
    void acceptsGroundedDraftWithExactStatusReasonAndCloseMinutes() {
        var result = verifier.verify("Your order is READY. Delay is NO_RIDER_AVAILABLE; ETA is about 13 minutes.", sampleFacts());
        assertThat(result.passed()).isTrue();
    }

    @Test
    void rejectsWrongStatus() {
        var result = verifier.verify("Your order has been DELIVERED.", sampleFacts());
        assertThat(result.passed()).isFalse();
        assertThat(result.reason()).contains("DELIVERED");
    }

    @Test
    void rejectsWrongMinutes() {
        var result = verifier.verify("Your order is READY and will arrive in 35 minutes.", sampleFacts());
        assertThat(result.passed()).isFalse();
        assertThat(result.reason()).contains("35 minutes");
    }

    @Test
    void rejectsWrongDelayCause() {
        var result = verifier.verify("Your order is READY, delayed by RESTAURANT_SLOW_PREP.", sampleFacts());
        assertThat(result.passed()).isFalse();
        assertThat(result.reason()).contains("RESTAURANT_SLOW_PREP");
    }
}
