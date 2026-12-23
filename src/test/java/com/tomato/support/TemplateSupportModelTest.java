package com.tomato.support;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class TemplateSupportModelTest {

    private final TemplateSupportModel model = new TemplateSupportModel();

    @Test
    void rendersNoActiveOrdersMessage() {
        String answer = model.generateAnswer("where is my order?", Map.of("no_active_orders", true));
        assertThat(answer).containsIgnoringCase("no active orders");
    }

    @Test
    void rendersStatusEtaAndDelayReason() {
        Map<String, Object> facts = Map.of(
                "order", Map.of("status", "PICKED_UP", "payment_status", "PAID"),
                "rider_progress", Map.of("eta_minutes", 9),
                "delay", new DelayResult(true, DelayReason.TRANSIT_DELAY, List.of(), Map.of(), 7)
        );
        String answer = model.generateAnswer("why is it late?", facts);
        assertThat(answer).contains("PICKED_UP", "9 minutes", "TRANSIT_DELAY", "7 minutes");
    }
}
