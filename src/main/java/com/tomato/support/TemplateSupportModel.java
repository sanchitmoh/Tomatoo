package com.tomato.support;

import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

/**
 * Deterministic template fallback built from the exact same tool facts.
 * Guarantees /api/support/ask always returns an accurate, grounded answer even if the LLM is unavailable or lies.
 */
@Component("templateSupportModel")
public class TemplateSupportModel implements SupportModel {

    @Override
    @SuppressWarnings("unchecked")
    public String generateAnswer(String question, Map<String, Object> facts) {
        if (facts.containsKey("no_active_orders") && Boolean.TRUE.equals(facts.get("no_active_orders"))) {
            return "You currently have no active orders.";
        }

        Object orderObj = facts.get("order");
        if (!(orderObj instanceof Map<?, ?> rawOrder)) {
            Object myOrders = facts.get("my_orders");
            if (myOrders instanceof List<?> list && !list.isEmpty()) {
                return "You have " + list.size() + " active order(s). Please share an order_id for specific details.";
            }
            return "I do not have order details available right now.";
        }

        Map<String, Object> order = (Map<String, Object>) rawOrder;
        String status = String.valueOf(order.getOrDefault("status", "UNKNOWN"));
        String paymentStatus = String.valueOf(order.getOrDefault("payment_status", "PENDING"));

        StringBuilder sb = new StringBuilder();
        sb.append("Your order is currently ").append(status);
        if ("PLACED".equals(status) && !"PAID".equals(paymentStatus)) {
            sb.append(" and awaiting payment");
        }
        sb.append(".");

        Object progressObj = facts.get("rider_progress");
        if (progressObj instanceof Map<?, ?> progress) {
            Object etaMinutes = progress.get("eta_minutes");
            if (etaMinutes instanceof Number n && n.longValue() > 0) {
                sb.append(" Estimated arrival is about ").append(n.longValue()).append(" minutes.");
            }
        }

        Object delayObj = facts.get("delay");
        if (delayObj instanceof DelayResult dr && dr.late() && dr.primary() != null) {
            sb.append(" The order is delayed due to ").append(dr.primary().name());
            if (dr.minutesOver() > 0) {
                sb.append(" (").append(dr.minutesOver()).append(" minutes over target)");
            }
            sb.append(".");
        }

        return sb.toString();
    }
}
