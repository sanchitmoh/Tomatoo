package com.tomato.support;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Periodically classifies active orders (oldest-first, bounded batch) and writes one
 * DELAY_FLAGGED event per (order_id, primary reason) so ops dashboards and the support agent read the same record.
 */
@Component
public class DelayFlagJob {

    private static final Logger log = LoggerFactory.getLogger(DelayFlagJob.class);
    private static final int MAX_ORDERS_PER_RUN = 500;

    private final JdbcTemplate jdbc;
    private final DelayClassifier classifier;
    private final ObjectMapper objectMapper;

    public DelayFlagJob(JdbcTemplate jdbc, DelayClassifier classifier, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.classifier = classifier;
        this.objectMapper = objectMapper;
    }

    @Scheduled(fixedDelay = 60_000)
    public int flagDelayedOrders() {
        List<UUID> activeIds = jdbc.query(
                "SELECT id FROM orders WHERE status NOT IN ('DELIVERED','CANCELLED') ORDER BY created_at ASC LIMIT ?",
                (rs, i) -> rs.getObject("id", UUID.class),
                MAX_ORDERS_PER_RUN
        );
        if (activeIds.isEmpty()) {
            return 0;
        }
        Set<String> alreadyFlagged = loadExistingFlags(activeIds);

        int flagged = 0;
        for (UUID orderId : activeIds) {
            DelayResult result = classifier.classifyOrder(orderId);
            if (result == null || !result.late() || result.primary() == null) {
                continue;
            }
            String reason = result.primary().name();
            String flagKey = orderId + ":" + reason;
            if (!alreadyFlagged.add(flagKey)) {
                continue;
            }
            try {
                String json = objectMapper.writeValueAsString(Map.of(
                        "reason", reason,
                        "minutes_over", result.minutesOver(),
                        "contributing", result.contributing().stream().map(Enum::name).toList()
                ));
                jdbc.update(
                        "INSERT INTO order_events (order_id, type, actor, data) VALUES (?, 'DELAY_FLAGGED', 'delay_classifier', ?::jsonb)",
                        orderId, json
                );
                flagged++;
            } catch (Exception ex) {
                log.warn("Failed to record DELAY_FLAGGED for order {}: {}", orderId, ex.getMessage());
            }
        }
        return flagged;
    }

    private Set<String> loadExistingFlags(List<UUID> orderIds) {
        String placeholders = String.join(",", orderIds.stream().map(id -> "?").toList());
        Set<String> flags = new HashSet<>();
        jdbc.query(
                "SELECT order_id, data->>'reason' AS reason FROM order_events "
                        + "WHERE type = 'DELAY_FLAGGED' AND order_id IN (" + placeholders + ")",
                rs -> {
                    flags.add(rs.getObject("order_id", UUID.class) + ":" + rs.getString("reason"));
                },
                orderIds.toArray()
        );
        return flags;
    }
}
