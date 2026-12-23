package com.tomato.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.common.AuthenticatedActor;
import com.tomato.common.ErrorCode;
import com.tomato.common.IdGenerator;
import com.tomato.common.Role;
import com.tomato.common.TomatoException;
import com.tomato.tracking.TrackBus;
import com.tomato.tracking.TrackEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
public class OrderService {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final OrderRequestParser parser;
    private final IdempotencyRepository idempotency;
    private final OrderStateMachine stateMachine;
    private final IdGenerator ids;
    private final TrackBus trackBus;

    public OrderService(JdbcTemplate jdbc,
                        TransactionTemplate tx,
                        OrderRequestParser parser,
                        IdempotencyRepository idempotency,
                        OrderStateMachine stateMachine,
                        IdGenerator ids,
                        TrackBus trackBus) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.parser = parser;
        this.idempotency = idempotency;
        this.stateMachine = stateMachine;
        this.ids = ids;
        this.trackBus = trackBus;
    }

    public CreateOrderResult createOrder(AuthenticatedActor actor, String idempotencyKey, JsonNode rawBody) {
        if (actor.role() != Role.CUSTOMER) {
            throw new TomatoException(ErrorCode.FORBIDDEN, "Only customers can place orders");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank() || idempotencyKey.length() > 128) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Idempotency-Key header is required (1-128 chars)");
        }

        String requestHash = CanonicalHash.sha256(rawBody);

        // Fast-path lookup avoids write/rollback churn on sequential retries.
        var existing = idempotency.find(actor.id(), idempotencyKey);
        if (existing.isPresent()) {
            return resolveReplay(existing.get(), requestHash);
        }

        var parsed = parser.parse(rawBody);

        var coords = jdbc.query(
                "SELECT lat, lng FROM restaurants WHERE id = ?",
                (rs, i) -> new double[]{rs.getDouble("lat"), rs.getDouble("lng")},
                parsed.restaurantId()
        );
        if (coords.isEmpty()) {
            throw new TomatoException(ErrorCode.NOT_FOUND, "Restaurant not found");
        }
        double pickupLat = coords.getFirst()[0];
        double pickupLng = coords.getFirst()[1];

        ResolvedOrderPricing pricing = resolvePricing(parsed);

        UUID orderId = ids.newId();
        boolean inserted = Boolean.TRUE.equals(tx.execute(status -> {
            jdbc.update("""
                    INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
                                        pickup_lat, pickup_lng, drop_lat, drop_lng)
                    VALUES (?, ?, ?, 'PLACED', 'PENDING', ?, ?, ?, ?, ?)""",
                    orderId, actor.id(), parsed.restaurantId(), pricing.total(),
                    pickupLat, pickupLng, parsed.dropLat(), parsed.dropLng()
            );
            for (var item : pricing.items()) {
                jdbc.update(
                        "INSERT INTO order_items (order_id, line_no, name, qty, unit_price) VALUES (?, ?, ?, ?, ?)",
                        orderId, item.lineNo(), item.name(), item.qty(), item.unitPrice()
                );
            }
            jdbc.update(
                    "INSERT INTO order_events (order_id, type, actor, data) VALUES (?, 'ORDER_PLACED', ?, '{}'::jsonb)",
                    orderId, "customer:" + actor.id()
            );

            boolean keyInserted = idempotency.tryInsert(actor.id(), idempotencyKey, requestHash, orderId);
            if (!keyInserted) {
                status.setRollbackOnly();
            }
            return keyInserted;
        }));

        if (!inserted) {
            var winner = idempotency.find(actor.id(), idempotencyKey)
                    .orElseThrow(() -> new TomatoException(ErrorCode.INTERNAL_ERROR, "Idempotency conflict resolution failed"));
            return resolveReplay(winner, requestHash);
        }

        return new CreateOrderResult(loadOrderView(orderId), false);
    }

    public OrderView getOrder(UUID orderId, AuthenticatedActor actor) {
        OrderView view = loadOrderViewOrNull(orderId);
        if (view == null || !canView(view, actor)) {
            // Return 404 for foreign orders so IDs cannot be probed.
            throw new TomatoException(ErrorCode.NOT_FOUND, "Order not found");
        }
        return view;
    }

    public OrderView transition(UUID orderId, OrderStatus to, String reason, AuthenticatedActor actor) {
        stateMachine.transition(orderId, to, reason, actor);
        return loadOrderView(orderId);
    }

    private CreateOrderResult resolveReplay(IdempotencyRepository.StoredKey stored, String requestHash) {
        if (!stored.requestHash().equals(requestHash)) {
            throw new TomatoException(ErrorCode.IDEMPOTENCY_KEY_REUSED, "Idempotency-Key was already used with a different request body");
        }
        return new CreateOrderResult(loadOrderView(stored.orderId()), true);
    }

    private boolean canView(OrderView view, AuthenticatedActor actor) {
        return switch (actor.role()) {
            case ADMIN -> true;
            case CUSTOMER -> actor.id().equals(view.customerId());
            case RESTAURANT -> actor.id().equals(view.restaurantId());
            case RIDER -> actor.id().equals(view.riderId());
        };
    }

    private OrderView loadOrderView(UUID orderId) {
        OrderView view = loadOrderViewOrNull(orderId);
        if (view == null) {
            throw new TomatoException(ErrorCode.NOT_FOUND, "Order not found");
        }
        return view;
    }

    private OrderView loadOrderViewOrNull(UUID orderId) {
        Integer etaSeconds = trackBus.lastEvent(orderId)
                .map(TrackEvent::etaSeconds)
                .orElse(null);
        var rows = jdbc.query(
                """
                SELECT id, customer_id, restaurant_id, status, payment_status, total,
                       pickup_lat, pickup_lng, drop_lat, drop_lng, rider_id,
                       cancelled_by, cancel_reason, created_at, accepted_at, ready_at,
                       assigned_at, picked_up_at, delivered_at
                FROM orders WHERE id = ?""",
                (rs, i) -> new OrderView(
                        rs.getObject("id", UUID.class),
                        rs.getObject("customer_id", UUID.class),
                        rs.getObject("restaurant_id", UUID.class),
                        OrderStatus.valueOf(rs.getString("status")),
                        PaymentStatus.valueOf(rs.getString("payment_status")),
                        rs.getLong("total"),
                        rs.getDouble("pickup_lat"),
                        rs.getDouble("pickup_lng"),
                        rs.getDouble("drop_lat"),
                        rs.getDouble("drop_lng"),
                        rs.getObject("rider_id", UUID.class),
                        etaSeconds,
                        rs.getString("cancelled_by"),
                        rs.getString("cancel_reason"),
                        toInstant(rs.getTimestamp("created_at")),
                        toInstant(rs.getTimestamp("accepted_at")),
                        toInstant(rs.getTimestamp("ready_at")),
                        toInstant(rs.getTimestamp("assigned_at")),
                        toInstant(rs.getTimestamp("picked_up_at")),
                        toInstant(rs.getTimestamp("delivered_at")),
                        loadItems(orderId)
                ),
                orderId
        );
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private List<OrderView.ItemView> loadItems(UUID orderId) {
        return jdbc.query(
                "SELECT line_no, name, qty, unit_price FROM order_items WHERE order_id = ? ORDER BY line_no",
                (rs, i) -> new OrderView.ItemView(
                        rs.getInt("line_no"),
                        rs.getString("name"),
                        rs.getInt("qty"),
                        rs.getLong("unit_price")
                ),
                orderId
        );
    }

    private Instant toInstant(Timestamp ts) {
        return ts != null ? ts.toInstant() : null;
    }

    private ResolvedOrderPricing resolvePricing(OrderRequestParser.ParsedOrderRequest parsed) {
        boolean hasCatalogItems = parsed.items().stream().anyMatch(i -> i.menuItemId() != null);
        if (!hasCatalogItems) {
            return new ResolvedOrderPricing(parsed.items(), parsed.total());
        }

        List<OrderRequestParser.ParsedItem> resolved = new java.util.ArrayList<>(parsed.items().size());
        long total = 0L;
        try {
            for (var item : parsed.items()) {
                if (item.menuItemId() == null) {
                    resolved.add(item);
                    total = Math.addExact(total, Math.multiplyExact((long) item.qty(), item.unitPrice()));
                    continue;
                }
                var rows = jdbc.query(
                        """
                        SELECT name, price_paise FROM menu_items
                        WHERE id = ? AND restaurant_id = ? AND active = true""",
                        (rs, i) -> new Object[]{rs.getString("name"), rs.getLong("price_paise")},
                        item.menuItemId(), parsed.restaurantId()
                );
                if (rows.isEmpty()) {
                    throw new TomatoException(ErrorCode.NOT_FOUND, "Menu item not found or inactive: " + item.menuItemId());
                }
                String name = (String) rows.getFirst()[0];
                long unitPrice = (long) rows.getFirst()[1];
                resolved.add(new OrderRequestParser.ParsedItem(item.lineNo(), item.menuItemId(), name, item.qty(), unitPrice));
                total = Math.addExact(total, Math.multiplyExact((long) item.qty(), unitPrice));
            }
        } catch (ArithmeticException ex) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Order total overflows supported range");
        }

        if (total <= 0) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED, "Order total must be greater than 0");
        }
        if (parsed.clientTotal() != null && parsed.clientTotal() != total) {
            throw new TomatoException(ErrorCode.VALIDATION_FAILED,
                    "Client total does not match authoritative menu total (" + total + ")");
        }
        return new ResolvedOrderPricing(resolved, total);
    }

    private record ResolvedOrderPricing(List<OrderRequestParser.ParsedItem> items, long total) {}

    public record CreateOrderResult(OrderView order, boolean replayed) {}
}
