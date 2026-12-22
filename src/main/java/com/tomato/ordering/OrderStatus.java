package com.tomato.ordering;

public enum OrderStatus {
    PLACED,
    ACCEPTED,
    READY,
    PICKED_UP,
    DELIVERED,
    CANCELLED;

    public static OrderStatus from(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("status must not be blank");
        }
        return valueOf(raw.trim().toUpperCase());
    }
}
