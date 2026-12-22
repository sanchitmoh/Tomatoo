package com.tomato.common;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Arrays;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class JwtLatencyBenchTest {

    @Test
    void jwtVerifyP95StaysWithinOneMillisecondBudget() {
        var clock = new MutableClock(Instant.now());
        var jwt = new JwtService(new JwtProperties("bench-secret-key-must-be-at-least-32-bytes-long!!", 12, "tomato-live"), clock);
        String token = jwt.mint(UUID.randomUUID(), Role.RIDER);

        // Warmup JIT
        for (int i = 0; i < 2_000; i++) {
            jwt.verify(token);
        }

        int iterations = 10_000;
        long[] nanos = new long[iterations];
        for (int i = 0; i < iterations; i++) {
            long start = System.nanoTime();
            jwt.verify(token);
            nanos[i] = System.nanoTime() - start;
        }
        Arrays.sort(nanos);
        double p95Ms = nanos[(int) (iterations * 0.95)] / 1_000_000.0;

        assertThat(p95Ms)
                .as("JWT verification p95 (%.3f ms) must fit inside Section 4 1ms budget", p95Ms)
                .isLessThanOrEqualTo(1.0);
    }
}
