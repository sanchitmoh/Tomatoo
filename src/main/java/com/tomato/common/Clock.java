package com.tomato.common;

import java.time.Instant;

/**
 * Seam for time-dependent logic. Two real adapters: SystemClock (production) and MutableClock (tests).
 */
public interface Clock {
    Instant now();
}
