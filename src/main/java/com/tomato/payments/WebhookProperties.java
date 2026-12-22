package com.tomato.payments;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Arrays;
import java.util.List;

/**
 * Supports comma-separated secrets in WEBHOOK_SECRET for zero-downtime key rotation.
 */
@ConfigurationProperties(prefix = "tomato.webhook")
public record WebhookProperties(String secret) {

    public List<String> secrets() {
        if (secret == null || secret.isBlank()) {
            return List.of();
        }
        return Arrays.stream(secret.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
