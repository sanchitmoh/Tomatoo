package com.tomato.support;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SupportPropertiesTest {

    @Test
    void rejectsBlankModelId() {
        assertThatThrownBy(() -> new SupportProperties("  ", "key"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("OPENROUTER_MODEL");
    }

    @Test
    void allowsBlankApiKeyForFallbackMode() {
        var props = new SupportProperties("openai/gpt-4o-mini", "");
        assertThat(props.hasApiKey()).isFalse();
    }
}
