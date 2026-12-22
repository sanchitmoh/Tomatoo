package com.tomato.dispatch;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class CandidateFinderTest {

    @Test
    void widensRadiusBasedOnReadyAtAge() {
        assertThat(CandidateFinder.radiusMetersFor(Duration.ofSeconds(0))).isEqualTo(3_000);
        assertThat(CandidateFinder.radiusMetersFor(Duration.ofSeconds(20))).isEqualTo(3_000);
        assertThat(CandidateFinder.radiusMetersFor(Duration.ofSeconds(21))).isEqualTo(5_000);
        assertThat(CandidateFinder.radiusMetersFor(Duration.ofSeconds(60))).isEqualTo(5_000);
        assertThat(CandidateFinder.radiusMetersFor(Duration.ofSeconds(61))).isEqualTo(8_000);
        assertThat(CandidateFinder.radiusMetersFor(Duration.ofMinutes(5))).isEqualTo(8_000);
    }

    @Test
    void ranksIdleRiderAheadOfSlightlyCloserLoadedRider() {
        double idleScore = CandidateFinder.rankScore(900, 0);
        double loadedScore = CandidateFinder.rankScore(400, 1);
        assertThat(idleScore).isLessThan(loadedScore);
    }
}
