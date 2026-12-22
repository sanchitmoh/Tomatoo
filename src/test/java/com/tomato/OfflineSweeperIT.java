package com.tomato;

import com.tomato.fleet.LocationStore;
import com.tomato.fleet.OfflineSweeper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.UUID;

import static com.tomato.Phase3TestFixtures.clearRedis;
import static org.assertj.core.api.Assertions.assertThat;

@TestPropertySource(properties = "tomato.dispatch.schedulers-enabled=false")
class OfflineSweeperIT extends IntegrationTestBase {

    @Autowired JdbcTemplate jdbc;
    @Autowired StringRedisTemplate redis;
    @Autowired LocationStore locationStore;
    @Autowired OfflineSweeper offlineSweeper;

    @BeforeEach
    void resetRedis() {
        clearRedis(redis);
    }

    @Test
    void removesSilentRiderAndKeepsOnlineRider() {
        UUID activeRider = UUID.randomUUID();
        UUID staleRider = UUID.randomUUID();
        long now = System.currentTimeMillis();

        locationStore.recordPing(activeRider, 19.076, 72.877, now);
        locationStore.recordPing(staleRider, 19.076, 72.877, now - 65_000L);

        int removed = offlineSweeper.sweep();
        assertThat(removed).isEqualTo(1);
        assertThat(redis.opsForZSet().score(LocationStore.SEEN_KEY, activeRider.toString())).isNotNull();
        assertThat(redis.opsForZSet().score(LocationStore.SEEN_KEY, staleRider.toString())).isNull();
        assertThat(redis.opsForZSet().score(LocationStore.GEO_KEY, staleRider.toString())).isNull();
    }
}
