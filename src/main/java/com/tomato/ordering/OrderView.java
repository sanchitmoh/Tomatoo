package com.tomato.ordering;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderView(
        UUID id,
        UUID customerId,
        UUID restaurantId,
        OrderStatus status,
        PaymentStatus paymentStatus,
        long total,
        double pickupLat,
        double pickupLng,
        double dropLat,
        double dropLng,
        UUID riderId,
        Integer etaSeconds,
        String cancelledBy,
        String cancelReason,
        Instant createdAt,
        Instant acceptedAt,
        Instant readyAt,
        Instant assignedAt,
        Instant pickedUpAt,
        Instant deliveredAt,
        List<ItemView> items
) {
    public record ItemView(int lineNo, String name, int qty, long unitPrice) {}
}
