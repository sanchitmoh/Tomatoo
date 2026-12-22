package com.tomato.fleet;

import com.tomato.common.ErrorCode;
import com.tomato.common.TomatoException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocationValidationTest {

    private final long now = 1_766_300_000_000L;

    @Test
    void acceptsValidCoordinatesAndTimestamp() {
        assertThatCode(() -> LocationService.validatePing(19.0760, 72.8777, now, now)).doesNotThrowAnyException();
        assertThatCode(() -> LocationService.validatePing(-33.86, 151.20, now + 9_000, now)).doesNotThrowAnyException();
    }

    @Test
    void rejectsOutOfRangeCoordsAndFutureTimestamps() {
        assertThatThrownBy(() -> LocationService.validatePing(91.0, 72.8, now, now))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> LocationService.validatePing(19.0, 181.0, now, now))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
        assertThatThrownBy(() -> LocationService.validatePing(19.0, 72.8, now + 11_000, now))
                .isInstanceOf(TomatoException.class)
                .extracting(e -> ((TomatoException) e).code())
                .isEqualTo(ErrorCode.VALIDATION_FAILED);
    }
}
