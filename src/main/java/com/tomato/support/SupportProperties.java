package com.tomato.support;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for AI support. OPENROUTER_MODEL is validated non-blank at startup.
 * If OPENROUTER_API_KEY is blank, SupportAgent falls back cleanly to TemplateSupportModel.
 */
@ConfigurationProperties(prefix = "tomato.support")
public record SupportProperties(
        String openrouterModel,
        String openrouterApiKey
) {
    public SupportProperties {
        if (openrouterModel == null || openrouterModel.isBlank()) {
            throw new IllegalArgumentException("OPENROUTER_MODEL must be set and non-blank");
        }
        if (openrouterApiKey == null) {
            openrouterApiKey = "";
        }
    }

    public boolean hasApiKey() {
        return !openrouterApiKey.isBlank();
    }
}
