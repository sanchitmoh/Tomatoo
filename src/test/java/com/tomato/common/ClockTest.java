package com.tomato.common;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;

class ClockTest {

    @Test
    void mutableClockAdvancesDeterministically() {
        Instant start = Instant.parse("2026-12-22T00:00:00Z");
        MutableClock clock = new MutableClock(start);

        assertThat(clock.now()).isEqualTo(start);
        clock.advance(Duration.ofSeconds(31));
        assertThat(clock.now()).isEqualTo(start.plusSeconds(31));
    }
}
