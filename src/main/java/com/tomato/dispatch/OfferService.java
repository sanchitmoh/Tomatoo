package com.tomato.dispatch;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.ErrorCode;
import com.tomato.common.Role;
import com.tomato.common.TomatoException;
import com.tomato.common.TomatoMetrics;
import com.tomato.fleet.ActiveOrderIndex;
import com.tomato.tracking.TrackBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class OfferService {

    private static final Logger log = LoggerFactory.getLogger(OfferService.class);

    private final JdbcTemplate jdbc;
    private final SlotCoordinator slotCoordinator;
    private final ActiveOrderIndex activeOrderIndex;
    private final TomatoMetrics metrics;
    private final TrackBus trackBus;

    public OfferService(JdbcTemplate jdbc,
                        SlotCoordinator slotCoordinator,
                        ActiveOrderIndex activeOrderIndex,
                        TomatoMetrics metrics,
                        TrackBus trackBus) {
        this.jdbc = jdbc;
        this.slotCoordinator = slotCoordinator;
        this.activeOrderIndex = activeOrderIndex;
        this.metrics = metrics;
        this.trackBus = trackBus;
    }

    public List<OfferView> listPendingOffers(UUID riderId, AuthenticatedActor actor) {
        assertRiderOwner(riderId, actor);
        return jdbc.query(
                """
                SELECT o.id AS offer_id, o.order_id, o.expires_at,
                       ord.pickup_lat, ord.pickup_lng, ord.drop_lat, ord.drop_lng
                FROM offers o
                JOIN orders ord ON ord.id = o.order_id
                WHERE o.rider_id = ? AND o.status = 'PENDING' AND o.expires_at > now()
                ORDER BY o.expires_at""",
                (rs, i) -> new OfferView(
                        rs.getObject("offer_id", UUID.class),
                        rs.getObject("order_id", UUID.class),
                        rs.getTimestamp("expires_at").toInstant(),
                        new Coords(rs.getDouble("pickup_lat"), rs.getDouble("pickup_lng")),
                        new Coords(rs.getDouble("drop_lat"), rs.getDouble("drop_lng"))
                ),
                riderId
        );
    }

    @Transactional
    public AcceptResponse accept(UUID riderId, UUID offerId, AuthenticatedActor actor) {
        assertRiderOwner(riderId, actor);

        // Lookup offer metadata before locking orders (global lock order: orders → offers → riders).
        List<OfferMeta> metas = jdbc.query(
                "SELECT order_id, rider_id FROM offers WHERE id = ?",
                (rs, i) -> new OfferMeta(rs.getObject("order_id", UUID.class), rs.getObject("rider_id", UUID.class)),
                offerId
        );
        if (metas.isEmpty()) {
            throw new TomatoException(ErrorCode.NOT_FOUND, "Offer not found");
        }
        OfferMeta meta = metas.getFirst();
        if (!meta.riderId().equals(riderId)) {
            // Return 404 for offers owned by another rider so offer IDs cannot be probed.
            throw new TomatoException(ErrorCode.NOT_FOUND, "Offer not found");
        }

        // Lock order row first.
        jdbc.query("SELECT 1 FROM orders WHERE id = ? FOR UPDATE", rs -> null, meta.orderId());

        // Compare-and-set offer using DB clock (correct even if ExpirySweeper has not run yet).
        int offerUpdated = jdbc.update(
                """
                UPDATE offers SET status = 'ACCEPTED', responded_at = now()
                WHERE id = ? AND rider_id = ? AND status = 'PENDING' AND expires_at > now()""",
                offerId, riderId
        );
        if (offerUpdated == 0) {
            var check = jdbc.query(
                    "SELECT status, expires_at <= now() AS is_expired FROM offers WHERE id = ?",
                    (rs, i) -> new Object[]{rs.getString("status"), rs.getBoolean("is_expired")},
                    offerId
            );
            if (!check.isEmpty() && "PENDING".equals(check.getFirst()[0]) && Boolean.TRUE.equals(check.getFirst()[1])) {
                throw new TomatoException(ErrorCode.OFFER_EXPIRED, "Offer has expired");
            }
            if (!check.isEmpty() && "EXPIRED".equals(check.getFirst()[0])) {
                throw new TomatoException(ErrorCode.OFFER_EXPIRED, "Offer has expired");
            }
            throw new TomatoException(ErrorCode.OFFER_NOT_PENDING, "Offer is no longer pending");
        }

        // Compare-and-set orders.rider_id once.
        int orderUpdated = jdbc.update(
                """
                UPDATE orders SET rider_id = ?, assigned_at = now()
                WHERE id = ? AND status = 'READY' AND rider_id IS NULL""",
                riderId, meta.orderId()
        );
        if (orderUpdated == 0) {
            throw new TomatoException(ErrorCode.ORDER_UNAVAILABLE, "Order is no longer available");
        }

        jdbc.update(
                "INSERT INTO order_events (order_id, type, actor, data) VALUES (?, 'ORDER_ASSIGNED', ?, '{}'::jsonb)",
                meta.orderId(), "rider:" + riderId
        );
        metrics.offerCounter("accepted").increment();

        // Update Redis strictly after DB commit.
        UUID orderId = meta.orderId();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        activeOrderIndex.add(riderId, orderId);
                        trackBus.publishAssigned(orderId, riderId);
                    } catch (Exception ex) {
                        log.warn("afterCommit failed: {}", ex.getMessage());
                    }
                }
            });
        } else {
            activeOrderIndex.add(riderId, orderId);
            trackBus.publishAssigned(orderId, riderId);
        }

        return new AcceptResponse(offerId, meta.orderId(), riderId, "ACCEPTED");
    }

    @Transactional
    public DeclineResponse decline(UUID riderId, UUID offerId, AuthenticatedActor actor) {
        assertRiderOwner(riderId, actor);
        var orderId = slotCoordinator.decline(offerId, riderId)
                .orElseThrow(() -> new TomatoException(ErrorCode.OFFER_NOT_PENDING, "Offer is no longer pending or already expired"));
        return new DeclineResponse(offerId, orderId, "DECLINED");
    }

    private void assertRiderOwner(UUID riderId, AuthenticatedActor actor) {
        if (actor.role() != Role.RIDER || !actor.id().equals(riderId)) {
            throw new TomatoException(ErrorCode.FORBIDDEN, "Riders may only access their own offers");
        }
    }

    private record OfferMeta(UUID orderId, UUID riderId) {}

    public record Coords(double lat, double lng) {}

    public record OfferView(UUID offerId, UUID orderId, Instant expiresAt, Coords pickup, Coords drop) {}

    public record AcceptResponse(UUID offerId, UUID orderId, UUID riderId, String status) {}

    public record DeclineResponse(UUID offerId, UUID orderId, String status) {}
}
