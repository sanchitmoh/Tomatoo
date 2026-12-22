package com.tomato.common;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.charset.StandardCharsets;

@ConfigurationProperties(prefix = "tomato.jwt")
public record JwtProperties(
        String secret,
        long ttlHours,
        String issuer
) {
    public JwtProperties {
        if (secret == null || secret.isBlank()) {
            throw new IllegalArgumentException("JWT_SECRET must be set and non-blank");
        }
        if (secret.getBytes(StandardCharsets.UTF_8).length < 32) {
            throw new IllegalArgumentException("JWT_SECRET must be at least 32 bytes (256 bits) for HS256");
        }
        if (ttlHours <= 0) {
            ttlHours = 12;
        }
        if (issuer == null || issuer.isBlank()) {
            issuer = "tomato-live";
        }
    }
}
