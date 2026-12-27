package com.tomato.payments;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.ErrorCode;
import com.tomato.common.TomatoException;
import com.tomato.common.TomatoMetrics;
import com.tomato.ordering.OrderStatus;
import com.tomato.ordering.PaymentStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class PaymentService {

    private static final Logger log = LoggerFactory.getLogger(PaymentService.class);

    private final JdbcTemplate jdbc;
    private final SignatureVerifier verifier;
    private final ObjectMapper objectMapper;
    private final TomatoMetrics metrics;

    public PaymentService(JdbcTemplate jdbc, SignatureVerifier verifier, ObjectMapper objectMapper, TomatoMetrics metrics) {
        this.jdbc = jdbc;
        this.verifier = verifier;
        this.objectMapper = objectMapper;
        this.metrics = metrics;
    }

    @Transactional
    public WebhookResponse handleWebhook(String signatureHeader, byte[] rawBody) {
        try {
            verifier.verify(signatureHeader, rawBody);
        } catch (TomatoException ex) {
            metrics.webhookCounter("bad_signature").increment();
            throw ex;
        }

        WebhookPayload payload = parsePayload(rawBody);

        // Deduplicate by event_id inside the same transaction as the order update.
        int inserted = jdbc.update(
                """
                INSERT INTO payment_events (event_id, order_id, amount, outcome)
                VALUES (?, ?, ?, 'RECEIVED')
                ON CONFLICT (event_id) DO NOTHING""",
                payload.eventId(), payload.orderId(), payload.amount()
        );
        if (inserted == 0) {
            metrics.webhookCounter("duplicate").increment();
            return new WebhookResponse(false, true, "DUPLICATE");
        }

        var rows = jdbc.query(
                "SELECT status, payment_status, total FROM orders WHERE id = ? FOR UPDATE",
                (rs, i) -> new LockedOrder(
                        OrderStatus.valueOf(rs.getString("status")),
                        PaymentStatus.valueOf(rs.getString("payment_status")),
                        rs.getLong("total")
                ),
                payload.orderId()
        );

        if (rows.isEmpty()) {
            updateOutcome(payload.eventId(), "UNKNOWN_ORDER");
            log.warn("OPS_ALERT webhook for unknown order_id={} event_id={}", payload.orderId(), payload.eventId());
            return new WebhookResponse(false, false, "UNKNOWN_ORDER");
        }

        LockedOrder order = rows.getFirst();

        if (payload.amount() != order.total()) {
            updateOutcome(payload.eventId(), "AMOUNT_MISMATCH");
            jdbc.update(
                    "INSERT INTO order_events (order_id, type, actor, data) VALUES (?, 'PAYMENT_MISMATCH', 'payment_webhook', ?::jsonb)",
                    payload.orderId(),
                    toJson(java.util.Map.of("expected", order.total(), "received", payload.amount(), "event_id", payload.eventId()))
            );
            metrics.webhookCounter("mismatch").increment();
            log.warn("OPS_ALERT payment amount mismatch order_id={} expected={} received={}",
                    payload.orderId(), order.total(), payload.amount());
            return new WebhookResponse(false, false, "AMOUNT_MISMATCH");
        }

        if (order.status() == OrderStatus.CANCELLED) {
            jdbc.update("UPDATE orders SET payment_status = 'REFUND_PENDING' WHERE id = ?", payload.orderId());
            updateOutcome(payload.eventId(), "REFUND_PENDING");
            jdbc.update(
                    "INSERT INTO order_events (order_id, type, actor, data) VALUES (?, 'PAYMENT_REFUND_PENDING', 'payment_webhook', ?::jsonb)",
                    payload.orderId(), toJson(java.util.Map.of("event_id", payload.eventId()))
            );
            return new WebhookResponse(true, false, "REFUND_PENDING");
        }

        if (order.paymentStatus() == PaymentStatus.PAID) {
            updateOutcome(payload.eventId(), "IGNORED");
            jdbc.update(
                    "INSERT INTO order_events (order_id, type, actor, data) VALUES (?, 'DUPLICATE_CHARGE', 'payment_webhook', ?::jsonb)",
                    payload.orderId(), toJson(java.util.Map.of("event_id", payload.eventId()))
            );
            log.warn("OPS_ALERT duplicate_charge order_id={} event_id={}", payload.orderId(), payload.eventId());
            return new WebhookResponse(false, false, "IGNORED");
        }

        jdbc.update("UPDATE orders SET payment_status = 'PAID' WHERE id = ?", payload.orderId());
        updateOutcome(payload.eventId(), "PAID");
        jdbc.update(
                "INSERT INTO order_events (order_id, type, actor, data) VALUES (?, 'PAYMENT_PAID', 'payment_webhook', ?::jsonb)",
                payload.orderId(), toJson(java.util.Map.of("event_id", payload.eventId(), "amount", payload.amount()))
        );
        metrics.webhookCounter("paid").increment();
        return new WebhookResponse(true, false, "PAID");
    }

    private void updateOutcome(String eventId, String outcome) {
        jdbc.update("UPDATE payment_events SET outcome = ? WHERE event_id = ?", outcome, eventId);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to serialize event data", ex);
        }
    }

    private WebhookPayload parsePayload(byte[] rawBody) {
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            if (root == null || !root.isObject()) {
                throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Webhook body must be a JSON object");
            }
            String eventId = textOf(root, "event_id", "eventId", "id");
            JsonNode source = (root.has("data") && root.get("data").isObject()) ? root.get("data") : root;
            String orderIdRaw = textOf(source, "order_id", "orderId");
            if (orderIdRaw == null) {
                orderIdRaw = textOf(root, "order_id", "orderId");
            }
            JsonNode amountNode = source.has("amount") ? source.get("amount") : root.get("amount");
            if (eventId == null || eventId.isBlank() || orderIdRaw == null || orderIdRaw.isBlank()
                    || amountNode == null || !amountNode.isIntegralNumber()) {
                throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Webhook requires event_id/id, order_id, and integer amount");
            }
            return new WebhookPayload(eventId.trim(), UUID.fromString(orderIdRaw.trim()), amountNode.asLong());
        } catch (TomatoException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Malformed webhook JSON");
        }
    }

    private String textOf(JsonNode root, String... keys) {
        for (String key : keys) {
            if (root.has(key) && !root.get(key).isNull()) {
                return root.get(key).asText();
            }
        }
        return null;
    }

    private record WebhookPayload(String eventId, UUID orderId, long amount) {}

    private record LockedOrder(OrderStatus status, PaymentStatus paymentStatus, long total) {}

    public record WebhookResponse(boolean processed, boolean duplicate, String outcome) {}
}
