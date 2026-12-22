package com.tomato.common;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtPropertiesTest {

    @Test
    void rejectsBlankSecret() {
        assertThatThrownBy(() -> new JwtProperties("   ", 12, "tomato-live"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("JWT_SECRET");
    }

    @Test
    void rejectsShortSecret() {
        assertThatThrownBy(() -> new JwtProperties("too-short-secret-31-bytes-12345", 12, "tomato-live"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("32 bytes");
    }

    @Test
    void acceptsValid32ByteSecretAndDefaultsTtl() {
        JwtProperties props = new JwtProperties("12345678901234567890123456789012", 0, "");
        assertThat(props.ttlHours()).isEqualTo(12);
        assertThat(props.issuer()).isEqualTo("tomato-live");
    }
}
