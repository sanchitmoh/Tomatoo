package com.tomato.support;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SupportPropertiesTest {

    @Test
    void rejectsBlankModelId() {
        assertThatThrownBy(() -> new SupportProperties("  ", "key"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("ANTHROPIC_MODEL");
    }

    @Test
    void allowsBlankApiKeyForFallbackMode() {
        var props = new SupportProperties("claude-haiku-5-5", "");
        assertThat(props.hasApiKey()).isFalse();
    }
}
