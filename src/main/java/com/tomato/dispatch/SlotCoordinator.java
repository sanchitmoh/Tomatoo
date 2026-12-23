package com.tomato.dispatch;

import com.tomato.common.TomatoMetrics;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Single owner of offer terminal transitions and rider slot release.
 * Every release executes the guarded offer status UPDATE first and only decrements
 * riders.reserved if that UPDATE matched a row — guaranteeing each slot is freed exactly once.
 * Must be called inside the caller's DB transaction.
 */
@Component
public class SlotCoordinator {

    private final JdbcTemplate jdbc;
    private final TomatoMetrics metrics;

    public SlotCoordinator(JdbcTemplate jdbc, TomatoMetrics metrics) {
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    /**
     * Moves an ACCEPTED offer for the order to COMPLETED and releases the rider's slot.
     */
    public Optional<UUID> onOrderDelivered(UUID orderId) {
        return endOfferForOrder(orderId, "COMPLETED", false);
    }

    /**
     * Moves any live offer (PENDING or ACCEPTED) for the order to CANCELLED and releases its slot.
     */
    public Optional<UUID> onOrderCancelled(UUID orderId) {
        return endOfferForOrder(orderId, "CANCELLED", true);
    }

    /**
     * Declines a rider's PENDING offer, releases their slot, and re-queues dispatch immediately.
     * Returns the orderId if the decline succeeded.
     */
    public Optional<UUID> decline(UUID offerId, UUID riderId) {
        List<UUID> orderIds = jdbc.query(
                """
                UPDATE offers
                SET status = 'DECLINED', responded_at = now()
                WHERE id = ? AND rider_id = ? AND status = 'PENDING' AND expires_at > now()
                RETURNING order_id""",
                (rs, i) -> rs.getObject("order_id", UUID.class),
                offerId, riderId
        );
        if (orderIds.isEmpty()) {
            return Optional.empty();
        }
        UUID orderId = orderIds.getFirst();
        jdbc.update("UPDATE riders SET reserved = reserved - 1 WHERE id = ?", riderId);
        jdbc.update(
                """
                INSERT INTO dispatch_jobs (order_id, status)
                VALUES (?, 'QUEUED')
                ON CONFLICT (order_id) WHERE status = 'QUEUED' DO NOTHING""",
                orderId
        );
        jdbc.queryForObject("SELECT pg_notify('dispatch', '')", Object.class);
        metrics.offerCounter("declined").increment();
        return Optional.of(orderId);
    }

    private Optional<UUID> endOfferForOrder(UUID orderId, String newStatus, boolean includePending) {
        String sql = includePending
                ? "UPDATE offers SET status = ?, responded_at = now() WHERE order_id = ? AND status IN ('PENDING', 'ACCEPTED') RETURNING rider_id"
                : "UPDATE offers SET status = ?, responded_at = now() WHERE order_id = ? AND status = 'ACCEPTED' RETURNING rider_id";
        List<UUID> riderIds = jdbc.query(
                sql,
                (rs, i) -> rs.getObject("rider_id", UUID.class),
                newStatus, orderId
        );
        if (riderIds.isEmpty()) {
            return Optional.empty();
        }
        UUID riderId = riderIds.getFirst();
        jdbc.update("UPDATE riders SET reserved = reserved - 1 WHERE id = ?", riderId);
        return Optional.of(riderId);
    }
}
