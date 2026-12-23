package com.tomato.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/admin")
public class AdminDelaysController {

    private final JdbcTemplate jdbc;
    private final DelayClassifier classifier;

    public AdminDelaysController(JdbcTemplate jdbc, DelayClassifier classifier) {
        this.jdbc = jdbc;
        this.classifier = classifier;
    }

    @GetMapping("/delays")
    public DelaysReport delays() {
        List<UUID> activeIds = jdbc.query(
                "SELECT id FROM orders WHERE status NOT IN ('DELIVERED','CANCELLED') ORDER BY created_at ASC LIMIT 200",
                (rs, i) -> rs.getObject("id", UUID.class)
        );
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<DelayedOrderView> lateOrders = new ArrayList<>();

        for (UUID orderId : activeIds) {
            DelayResult result = classifier.classifyOrder(orderId);
            if (result != null && result.late() && result.primary() != null) {
                counts.merge(result.primary().name(), 1, Integer::sum);
                lateOrders.add(new DelayedOrderView(
                        orderId,
                        result.primary().name(),
                        result.contributing().stream().map(Enum::name).toList(),
                        result.minutesOver(),
                        result.evidence()
                ));
            }
        }
        return new DelaysReport(counts, lateOrders);
    }

    public record DelayedOrderView(
            UUID orderId,
            String primary,
            List<String> contributing,
            int minutesOver,
            Map<String, Object> evidence
    ) {}

    public record DelaysReport(Map<String, Integer> counts, List<DelayedOrderView> lateOrders) {}
}
