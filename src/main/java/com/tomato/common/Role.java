package com.tomato.common;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

import java.util.Locale;

public enum Role {
    CUSTOMER("customer"),
    RESTAURANT("restaurant"),
    RIDER("rider"),
    ADMIN("admin");

    private final String value;

    Role(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static Role from(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("role must not be null");
        }
        String normalized = raw.trim().toLowerCase(Locale.ROOT);
        for (Role r : values()) {
            if (r.value.equals(normalized)) {
                return r;
            }
        }
        throw new IllegalArgumentException("Unknown role: " + raw);
    }
}
