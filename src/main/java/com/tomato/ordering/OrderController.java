package com.tomato.ordering;

import com.fasterxml.jackson.databind.JsonNode;
import com.tomato.common.AuthenticatedActor;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

    private final OrderService orderService;

    public OrderController(OrderService orderService) {
        this.orderService = orderService;
    }

    @PostMapping
    public ResponseEntity<OrderView> create(
            @AuthenticationPrincipal AuthenticatedActor actor,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody JsonNode body
    ) {
        var result = orderService.createOrder(actor, idempotencyKey, body);
        if (result.replayed()) {
            return ResponseEntity.ok()
                    .header("Idempotent-Replayed", "true")
                    .body(result.order());
        }
        return ResponseEntity.status(HttpStatus.CREATED).body(result.order());
    }

    @GetMapping("/{id}")
    public OrderView get(
            @PathVariable UUID id,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        return orderService.getOrder(id, actor);
    }

    @PostMapping("/{id}/status")
    public OrderView transition(
            @PathVariable UUID id,
            @Valid @RequestBody StatusChangeRequest req,
            @AuthenticationPrincipal AuthenticatedActor actor
    ) {
        return orderService.transition(id, req.status(), req.reason(), actor);
    }

    public record StatusChangeRequest(@NotNull OrderStatus status, @Size(max = 500) String reason) {}
}
