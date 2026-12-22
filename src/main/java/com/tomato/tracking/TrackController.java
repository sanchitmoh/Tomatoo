package com.tomato.tracking;

import com.tomato.common.AuthenticatedActor;
import com.tomato.common.ErrorCode;
import com.tomato.common.Role;
import com.tomato.common.TomatoException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * POST /api/orders/{id}/track-ticket, GET /api/orders/{id}/track (Bearer OR ?ticket=).
 */
@RestController
@RequestMapping("/api/orders/{orderId}")
public class TrackController {

    private static final Logger log = LoggerFactory.getLogger(TrackController.class);

    private final TrackTicketService ticketService;
    private final TrackBus trackBus;
    private final SseRegistry sseRegistry;
    private final JdbcTemplate jdbc;

    public TrackController(TrackTicketService ticketService, TrackBus trackBus, SseRegistry sseRegistry, JdbcTemplate jdbc) {
        this.ticketService = ticketService;
        this.trackBus = trackBus;
        this.sseRegistry = sseRegistry;
        this.jdbc = jdbc;
    }

    @PostMapping("/track-ticket")
    public Map<String, Object> issueTicket(
            @PathVariable UUID orderId,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        // Only owner customer or admin can get a ticket
        assertOwnerOrAdmin(orderId, actor);
        String ticket = ticketService.issueTicket(orderId, actor.id(), actor.role().value());
        return Map.of("ticket", ticket, "expires_in_seconds", 60);
    }

    @GetMapping(value = "/track", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter track(
            @PathVariable UUID orderId,
            @RequestParam(required = false) String ticket,
            @AuthenticationPrincipal(errorOnInvalidType = false) AuthenticatedActor actor
    ) {
        // Authenticate via Bearer OR single-use ticket
        if (actor == null && ticket == null) {
            throw new TomatoException(ErrorCode.UNAUTHENTICATED, "Authentication required");
        }

        if (ticket != null) {
            // Consume ticket atomically
            Optional<TrackTicketService.ValidatedTicket> validated = ticketService.consumeTicket(ticket, orderId);
            if (validated.isEmpty()) {
                throw new TomatoException(ErrorCode.UNAUTHENTICATED, "Invalid or expired ticket");
            }
            // Ticket validated; no further checks needed
        } else {
            // Bearer auth: verify ownership
            assertOwnerOrAdmin(orderId, actor);
        }

        // Build snapshot from track:last or from order row
        TrackEvent snapshot = trackBus.lastEvent(orderId).orElseGet(() -> buildSnapshotFromDb(orderId));

        return sseRegistry.register(orderId, snapshot);
    }

    private void assertOwnerOrAdmin(UUID orderId, AuthenticatedActor actor) {
        if (actor.isAdmin()) {
            return;
        }
        if (actor.role() == Role.CUSTOMER) {
            var rows = jdbc.query(
                    "SELECT 1 FROM orders WHERE id = ? AND customer_id = ?",
                    (rs, i) -> 1,
                    orderId, actor.id()
            );
            if (rows.isEmpty()) {
                throw new TomatoException(ErrorCode.NOT_FOUND, "Order not found");
            }
        } else {
            throw new TomatoException(ErrorCode.FORBIDDEN, "Only customers can track their orders");
        }
    }

    private TrackEvent buildSnapshotFromDb(UUID orderId) {
        var rows = jdbc.query(
                """
                SELECT status, rider_id
                FROM orders WHERE id = ?""",
                (rs, i) -> new Object[]{rs.getString("status"), rs.getObject("rider_id", UUID.class)},
                orderId
        );
        if (rows.isEmpty()) {
            throw new TomatoException(ErrorCode.NOT_FOUND, "Order not found");
        }
        String status = (String) rows.get(0)[0];
        UUID riderId = (UUID) rows.get(0)[1];

        TrackEvent.RiderSnapshot rider = null;
        if (riderId != null) {
            // Try to get rider position from Redis
            rider = getRiderPosition(riderId).orElse(null);
        }

        return TrackEvent.snapshot(orderId, status, rider, null, null, 0, System.currentTimeMillis());
    }

    private Optional<TrackEvent.RiderSnapshot> getRiderPosition(UUID riderId) {
        // Delegate to trackBus or inline here - for simplicity, inline a minimal version
        return Optional.empty(); // snapshot without rider position is acceptable
    }
}
