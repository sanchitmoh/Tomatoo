package com.tomato.dispatch;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class BatchingAndSurgeTest {

    @Test
    void batchingBonusLowersScoreBy600Meters() {
        double normal = CandidateFinder.rankScore(1000, 1, false, false);
        double batched = CandidateFinder.rankScore(1000, 1, false, true);
        assertThat(normal - batched).isEqualTo(600.0);
    }

    @Test
    void surgeModeRemovesLoadPenaltyAndWidensRadiusEarlier() {
        assertThat(CandidateFinder.radiusMetersFor(Duration.ofSeconds(10), false)).isEqualTo(3_000);
        assertThat(CandidateFinder.radiusMetersFor(Duration.ofSeconds(10), true)).isEqualTo(5_000);
        assertThat(CandidateFinder.radiusMetersFor(Duration.ofSeconds(25), true)).isEqualTo(8_000);

        assertThat(CandidateFinder.rankScore(1000, 1, true, false)).isEqualTo(1000.0);
    }
}
