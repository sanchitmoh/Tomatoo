package com.tomato.fleet;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Single owner of Redis key rider:{id}:orders (active order IDs plus sentinel "-").
 * Never called inside a DB transaction — callers invoke add/remove strictly in afterCommit.
 */
@Component
public class ActiveOrderIndex {

    public static final String SENTINEL = "-";
    public static final Duration TTL = Duration.ofHours(24);

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;

    public ActiveOrderIndex(StringRedisTemplate redis, JdbcTemplate jdbc) {
        this.redis = redis;
        this.jdbc = jdbc;
    }

    public static String key(UUID riderId) {
        return "rider:" + riderId + ":orders";
    }

    public void add(UUID riderId, UUID orderId) {
        String key = key(riderId);
        redis.opsForSet().add(key, SENTINEL, orderId.toString());
        redis.expire(key, TTL);
    }

    public void remove(UUID riderId, UUID orderId) {
        String key = key(riderId);
        redis.opsForSet().remove(key, orderId.toString());
        redis.expire(key, TTL);
    }

    /**
     * Parses raw SMEMBERS returned from the ping pipeline.
     * If empty (key missing after Redis flush), rebuilds from Postgres and stores sentinel + active IDs.
     */
    public Set<UUID> resolveOrRebuild(UUID riderId, Set<String> rawMembers) {
        if (rawMembers == null || rawMembers.isEmpty()) {
            return rebuildFromPostgres(riderId);
        }
        Set<UUID> result = new HashSet<>();
        for (String member : rawMembers) {
            if (SENTINEL.equals(member) || member == null || member.isBlank()) {
                continue;
            }
            try {
                result.add(UUID.fromString(member));
            } catch (IllegalArgumentException ignored) {
                // Skip malformed entry
            }
        }
        return result;
    }

    public Set<UUID> rebuildFromPostgres(UUID riderId) {
        List<UUID> activeIds = jdbc.query(
                "SELECT id FROM orders WHERE rider_id = ? AND status IN ('READY','PICKED_UP')",
                (rs, i) -> rs.getObject("id", UUID.class),
                riderId
        );
        String key = key(riderId);
        // Write sentinel first so key always exists even if rider has 0 active orders.
        String[] members = new String[activeIds.size() + 1];
        members[0] = SENTINEL;
        for (int i = 0; i < activeIds.size(); i++) {
            members[i + 1] = activeIds.get(i).toString();
        }
        redis.opsForSet().add(key, members);
        redis.expire(key, TTL);
        return Set.copyOf(activeIds);
    }
}
