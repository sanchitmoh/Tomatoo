package com.tomato.ordering;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.AuthenticatedActor;
import com.tomato.common.ErrorCode;
import com.tomato.common.Role;
import com.tomato.common.TomatoException;
import com.tomato.dispatch.SlotCoordinator;
import com.tomato.fleet.ActiveOrderIndex;
import com.tomato.tracking.TrackBus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Array;
import java.sql.Connection;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Single compare-and-set transition engine enforcing Section 7 rules.
 * Every order status change goes through transition().
 */
@Service
public class OrderStateMachine {

    private static final Logger log = LoggerFactory.getLogger(OrderStateMachine.class);

    private final JdbcTemplate jdbc;
    private final SlotCoordinator slotCoordinator;
    private final ActiveOrderIndex activeOrderIndex;
    private final StringRedisTemplate redis;
    private final TrackBus trackBus;
    private final ObjectMapper objectMapper;

    public OrderStateMachine(JdbcTemplate jdbc,
                             SlotCoordinator slotCoordinator,
                             ActiveOrderIndex activeOrderIndex,
                             StringRedisTemplate redis,
                             TrackBus trackBus,
                             ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.slotCoordinator = slotCoordinator;
        this.activeOrderIndex = activeOrderIndex;
        this.redis = redis;
        this.trackBus = trackBus;
        this.objectMapper = objectMapper;
    }

    /**
     * Pure classification used by exhaustive StateMachineTest across all (from, to, role) triples.
     */
    public static TransitionDecision evaluate(OrderStatus from, OrderStatus to, Role role) {
        if (from == to) {
            return TransitionDecision.NO_OP;
        }
        return switch (to) {
            case ACCEPTED -> {
                if (from != OrderStatus.PLACED) yield TransitionDecision.ILLEGAL;
                yield (role == Role.RESTAURANT || role == Role.ADMIN)
                        ? TransitionDecision.ALLOW : TransitionDecision.FORBIDDEN;
            }
            case READY -> {
                if (from != OrderStatus.ACCEPTED) yield TransitionDecision.ILLEGAL;
                yield (role == Role.RESTAURANT || role == Role.ADMIN)
                        ? TransitionDecision.ALLOW : TransitionDecision.FORBIDDEN;
            }
            case PICKED_UP -> {
                if (from != OrderStatus.READY) yield TransitionDecision.ILLEGAL;
                yield (role == Role.RIDER || role == Role.ADMIN)
                        ? TransitionDecision.ALLOW : TransitionDecision.FORBIDDEN;
            }
            case DELIVERED -> {
                if (from != OrderStatus.PICKED_UP) yield TransitionDecision.ILLEGAL;
                yield (role == Role.RIDER || role == Role.ADMIN)
                        ? TransitionDecision.ALLOW : TransitionDecision.FORBIDDEN;
            }
            case CANCELLED -> switch (from) {
                case PLACED, ACCEPTED -> (role == Role.CUSTOMER || role == Role.RESTAURANT || role == Role.ADMIN)
                        ? TransitionDecision.ALLOW : TransitionDecision.FORBIDDEN;
                case READY -> (role == Role.RESTAURANT || role == Role.ADMIN)
                        ? TransitionDecision.ALLOW : TransitionDecision.FORBIDDEN;
                case PICKED_UP -> (role == Role.ADMIN)
                        ? TransitionDecision.ALLOW : TransitionDecision.FORBIDDEN;
                default -> TransitionDecision.ILLEGAL;
            };
            case PLACED -> TransitionDecision.ILLEGAL;
        };
    }

    @Transactional
    public TransitionResult transition(UUID orderId, OrderStatus to, String reason, AuthenticatedActor actor) {
        List<String> allowedFrom = allowedFromStates(to);
        if (allowedFrom.isEmpty()) {
            return handleZeroRows(orderId, to, actor);
        }

        // Fast ownership + role check for non-admin actors is embedded directly in SQL WHERE guards.
        int updated = executeCasUpdate(orderId, to, reason, actor, allowedFrom);
        if (updated == 1) {
            // Load riderId for trackBus
            UUID riderId = loadRiderId(orderId);
            
            if (to == OrderStatus.READY) {
                jdbc.update(
                        """
                        INSERT INTO dispatch_jobs (order_id, status)
                        VALUES (?, 'QUEUED')
                        ON CONFLICT (order_id) WHERE status = 'QUEUED' DO NOTHING""",
                        orderId
                );
                jdbc.queryForObject("SELECT pg_notify('dispatch', '')", Object.class);
            } else if (to == OrderStatus.DELIVERED) {
                slotCoordinator.onOrderDelivered(orderId).ifPresent(rId ->
                        afterCommit(() -> activeOrderIndex.remove(rId, orderId)));
            } else if (to == OrderStatus.CANCELLED) {
                slotCoordinator.onOrderCancelled(orderId).ifPresent(rId ->
                        afterCommit(() -> {
                            activeOrderIndex.remove(rId, orderId);
                            redis.convertAndSend(
                                    "rider:" + rId + ":feed",
                                    "{\"type\":\"offer_cancelled\",\"order_id\":\"" + orderId + "\"}"
                            );
                        }));
            }
            String eventType = "ORDER_" + to.name();
            String dataJson = serializeReasonJson(reason);
            jdbc.update(
                    "INSERT INTO order_events (order_id, type, actor, data) VALUES (?, ?, ?, ?::jsonb)",
                    orderId, eventType, actor.role().value() + ":" + actor.id(), dataJson
            );
            
            // Publish status event afterCommit
            UUID finalRiderId = riderId;
            afterCommit(() -> trackBus.publishStatus(orderId, to.name(), finalRiderId));
            
            return new TransitionResult(orderId, to, false);
        }

        return handleZeroRows(orderId, to, actor);
    }

    private int executeCasUpdate(UUID orderId, OrderStatus to, String reason, AuthenticatedActor actor, List<String> allowedFrom) {
        if (to == OrderStatus.CANCELLED && actor.isAdmin() && (reason == null || reason.isBlank())) {
            // Allow cancel from PLACED/ACCEPTED/READY without reason, but reject PICKED_UP without reason
            OrderRow current = loadOrderOr404(orderId);
            if (current.status() == OrderStatus.PICKED_UP) {
                throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Reason is required when cancelling a PICKED_UP order");
            }
        }

        String[] fromArray = allowedFrom.toArray(String[]::new);
        return switch (to) {
            case ACCEPTED -> {
                if (!actor.isAdmin() && actor.role() != Role.RESTAURANT) yield 0;
                String sql = actor.isAdmin()
                        ? "UPDATE orders SET status='ACCEPTED', accepted_at=now() WHERE id=? AND status = ANY(?) AND payment_status='PAID'"
                        : "UPDATE orders SET status='ACCEPTED', accepted_at=now() WHERE id=? AND status = ANY(?) AND payment_status='PAID' AND restaurant_id=?";
                yield actor.isAdmin()
                        ? jdbc.update(con -> prepareWithArray(con, sql, orderId, fromArray, null))
                        : jdbc.update(con -> prepareWithArray(con, sql, orderId, fromArray, actor.id()));
            }
            case READY -> {
                if (!actor.isAdmin() && actor.role() != Role.RESTAURANT) yield 0;
                String sql = actor.isAdmin()
                        ? "UPDATE orders SET status='READY', ready_at=now() WHERE id=? AND status = ANY(?)"
                        : "UPDATE orders SET status='READY', ready_at=now() WHERE id=? AND status = ANY(?) AND restaurant_id=?";
                yield actor.isAdmin()
                        ? jdbc.update(con -> prepareWithArray(con, sql, orderId, fromArray, null))
                        : jdbc.update(con -> prepareWithArray(con, sql, orderId, fromArray, actor.id()));
            }
            case PICKED_UP -> {
                if (!actor.isAdmin() && actor.role() != Role.RIDER) yield 0;
                String sql = actor.isAdmin()
                        ? "UPDATE orders SET status='PICKED_UP', picked_up_at=now() WHERE id=? AND status = ANY(?)"
                        : "UPDATE orders SET status='PICKED_UP', picked_up_at=now() WHERE id=? AND status = ANY(?) AND rider_id=?";
                yield actor.isAdmin()
                        ? jdbc.update(con -> prepareWithArray(con, sql, orderId, fromArray, null))
                        : jdbc.update(con -> prepareWithArray(con, sql, orderId, fromArray, actor.id()));
            }
            case DELIVERED -> {
                if (!actor.isAdmin() && actor.role() != Role.RIDER) yield 0;
                String sql = actor.isAdmin()
                        ? "UPDATE orders SET status='DELIVERED', delivered_at=now() WHERE id=? AND status = ANY(?)"
                        : "UPDATE orders SET status='DELIVERED', delivered_at=now() WHERE id=? AND status = ANY(?) AND rider_id=?";
                yield actor.isAdmin()
                        ? jdbc.update(con -> prepareWithArray(con, sql, orderId, fromArray, null))
                        : jdbc.update(con -> prepareWithArray(con, sql, orderId, fromArray, actor.id()));
            }
            case CANCELLED -> {
                String actorLabel = actor.role().value() + ":" + actor.id();
                if (actor.isAdmin()) {
                    yield jdbc.update(
                            """
                            UPDATE orders
                            SET status='CANCELLED',
                                payment_status = CASE WHEN payment_status='PAID' THEN 'REFUND_PENDING' ELSE payment_status END,
                                cancelled_by=?, cancel_reason=?
                            WHERE id=? AND status IN ('PLACED','ACCEPTED','READY','PICKED_UP')""",
                            actorLabel, reason, orderId
                    );
                } else if (actor.role() == Role.RESTAURANT) {
                    yield jdbc.update(
                            """
                            UPDATE orders
                            SET status='CANCELLED',
                                payment_status = CASE WHEN payment_status='PAID' THEN 'REFUND_PENDING' ELSE payment_status END,
                                cancelled_by=?, cancel_reason=?
                            WHERE id=? AND restaurant_id=? AND status IN ('PLACED','ACCEPTED','READY')""",
                            actorLabel, reason, orderId, actor.id()
                    );
                } else if (actor.role() == Role.CUSTOMER) {
                    yield jdbc.update(
                            """
                            UPDATE orders
                            SET status='CANCELLED',
                                payment_status = CASE WHEN payment_status='PAID' THEN 'REFUND_PENDING' ELSE payment_status END,
                                cancelled_by=?, cancel_reason=?
                            WHERE id=? AND customer_id=? AND status IN ('PLACED','ACCEPTED')""",
                            actorLabel, reason, orderId, actor.id()
                    );
                }
                yield 0;
            }
            case PLACED -> 0;
        };
    }

    private java.sql.PreparedStatement prepareWithArray(Connection con, String sql, UUID orderId, String[] fromArray, UUID actorId)
            throws java.sql.SQLException {
        var ps = con.prepareStatement(sql);
        Array sqlArray = con.createArrayOf("text", fromArray);
        ps.setObject(1, orderId);
        ps.setArray(2, sqlArray);
        if (actorId != null) {
            ps.setObject(3, actorId);
        }
        return ps;
    }

    private TransitionResult handleZeroRows(UUID orderId, OrderStatus to, AuthenticatedActor actor) {
        OrderRow current = loadOrderOr404(orderId);
        boolean ownsResource = ownsOrder(current, actor);
        if (!ownsResource) {
            // Return 404 for foreign orders so IDs cannot be probed (consistent with OrderService.getOrder).
            throw new TomatoException(ErrorCode.NOT_FOUND, "Order not found");
        }
        if (current.status() == to) {
            return new TransitionResult(orderId, to, true);
        }
        TransitionDecision decision = evaluate(current.status(), to, actor.role());
        if (decision == TransitionDecision.FORBIDDEN) {
            throw new TomatoException(ErrorCode.FORBIDDEN, "Role " + actor.role().value() + " cannot move " + current.status() + " to " + to);
        }
        if (decision == TransitionDecision.ALLOW && to == OrderStatus.ACCEPTED && current.paymentStatus() != PaymentStatus.PAID) {
            throw new TomatoException(ErrorCode.PAYMENT_REQUIRED, "Order must be PAID before ACCEPTED",
                    Map.of("order_id", orderId.toString(), "payment_status", current.paymentStatus().name()));
        }
        throw new TomatoException(
                ErrorCode.ILLEGAL_TRANSITION,
                current.status() + " cannot move to " + to,
                Map.of("from", current.status().name(), "to", to.name())
        );
    }

    private boolean ownsOrder(OrderRow order, AuthenticatedActor actor) {
        return switch (actor.role()) {
            case ADMIN -> true;
            case CUSTOMER -> actor.id().equals(order.customerId());
            case RESTAURANT -> actor.id().equals(order.restaurantId());
            case RIDER -> actor.id().equals(order.riderId());
        };
    }

    private OrderRow loadOrderOr404(UUID orderId) {
        var rows = jdbc.query(
                "SELECT id, customer_id, restaurant_id, rider_id, status, payment_status FROM orders WHERE id = ?",
                (rs, i) -> new OrderRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        rs.getObject("rider_id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        PaymentStatus.valueOf(rs.getString("payment_status"))
                ),
                orderId
        );
        if (rows.isEmpty()) {
            throw new TomatoException(ErrorCode.NOT_FOUND, "Order not found");
        }
        return rows.getFirst();
    }

    private String serializeReasonJson(String reason) {
        if (reason == null || reason.isBlank()) {
            return "{}";
        }
        try {
            return objectMapper.writeValueAsString(Map.of("reason", reason));
        } catch (Exception ex) {
            throw new IllegalStateException("Unable to serialize event reason", ex);
        }
    }

    private UUID loadRiderId(UUID orderId) {
        var rows = jdbc.query(
                "SELECT rider_id FROM orders WHERE id = ?",
                (rs, i) -> rs.getObject("rider_id", UUID.class),
                orderId
        );
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        action.run();
                    } catch (Exception ex) {
                        log.warn("afterCommit side effect failed: {}", ex.getMessage());
                    }
                }
            });
        } else {
            action.run();
        }
    }

    private List<String> allowedFromStates(OrderStatus to) {
        Set<OrderStatus> set = EnumSet.noneOf(OrderStatus.class);
        return switch (to) {
            case ACCEPTED -> List.of(OrderStatus.PLACED.name());
            case READY -> List.of(OrderStatus.ACCEPTED.name());
            case PICKED_UP -> List.of(OrderStatus.READY.name());
            case DELIVERED -> List.of(OrderStatus.PICKED_UP.name());
            case CANCELLED -> List.of(OrderStatus.PLACED.name(), OrderStatus.ACCEPTED.name(), OrderStatus.READY.name(), OrderStatus.PICKED_UP.name());
            case PLACED -> List.of();
        };
    }

    public enum TransitionDecision {
        ALLOW,
        NO_OP,
        FORBIDDEN,
        ILLEGAL
    }

    public record TransitionResult(UUID orderId, OrderStatus status, boolean idempotentNoOp) {}

    private record OrderRow(
            UUID id,
            UUID customerId,
            UUID restaurantId,
            UUID riderId,
            OrderStatus status,
            PaymentStatus paymentStatus
    ) {}
}
