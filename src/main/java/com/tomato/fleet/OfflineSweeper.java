package com.tomato.fleet;

import com.tomato.common.Clock;
import com.tomato.common.TomatoMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Set;
import java.util.UUID;

/**
 * Removes riders silent for more than 60 s from geo:riders and riders:seen.
 * Raises an OPS_ALERT if an offline rider still holds an active order.
 */
@Component
public class OfflineSweeper {

    public static final long OFFLINE_CUTOFF_MS = 60_000L;
    private static final Logger log = LoggerFactory.getLogger(OfflineSweeper.class);

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final TomatoMetrics metrics;

    public OfflineSweeper(StringRedisTemplate redis, JdbcTemplate jdbc, Clock clock, TomatoMetrics metrics) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.clock = clock;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelay = 5_000)
    public int sweep() {
        long cutoff = clock.now().toEpochMilli() - OFFLINE_CUTOFF_MS;
        Set<String> stale = redis.opsForZSet().rangeByScore(LocationStore.SEEN_KEY, Double.NEGATIVE_INFINITY, cutoff);
        int removed = 0;
        if (stale != null && !stale.isEmpty()) {
            Object[] members = stale.toArray();
            redis.opsForZSet().remove(LocationStore.GEO_KEY, members);
            redis.opsForZSet().remove(LocationStore.SEEN_KEY, members);
            removed = stale.size();
            for (String riderId : stale) {
                alertIfHoldingActiveOrder(riderId);
            }
        }
        Long online = redis.opsForZSet().zCard(LocationStore.SEEN_KEY);
        metrics.setRidersOnline(online != null ? online : 0L);
        return removed;
    }

    private void alertIfHoldingActiveOrder(String riderIdRaw) {
        try {
            UUID riderId = UUID.fromString(riderIdRaw);
            Integer active = jdbc.queryForObject(
                    "SELECT count(*) FROM orders WHERE rider_id = ? AND status IN ('READY','PICKED_UP')",
                    Integer.class, riderId
            );
            if (active != null && active > 0) {
                log.warn("OPS_ALERT rider_offline rider_id={} active_orders={}", riderId, active);
            }
        } catch (IllegalArgumentException ignored) {
            // Skip malformed id
        }
    }
}
