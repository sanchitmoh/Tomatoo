package com.tomato.support;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for AI support. ANTHROPIC_MODEL is validated non-blank at startup.
 * If ANTHROPIC_API_KEY is blank, SupportAgent falls back cleanly to TemplateSupportModel.
 */
@ConfigurationProperties(prefix = "tomato.support")
public record SupportProperties(
        String anthropicModel,
        String anthropicApiKey
) {
    public SupportProperties {
        if (anthropicModel == null || anthropicModel.isBlank()) {
            throw new IllegalArgumentException("ANTHROPIC_MODEL must be set and non-blank");
        }
        if (anthropicApiKey == null) {
            anthropicApiKey = "";
        }
    }

    public boolean hasApiKey() {
        return !anthropicApiKey.isBlank();
    }
}
