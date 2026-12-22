package com.tomato.fleet;

import org.springframework.data.redis.connection.RedisGeoCommands;
import org.springframework.data.redis.connection.StringRedisConnection;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * Redis location store using a single pipelined round trip per ping (7 commands).
 * Zero Postgres writes on ping ingest.
 */
@Component
public class LocationStore {

    public static final String GEO_KEY = "geo:riders";
    public static final String SEEN_KEY = "riders:seen";
    public static final long TRAIL_TTL_SECONDS = 120L;
    public static final long ORDERS_TTL_SECONDS = 86_400L;

    private final StringRedisTemplate redis;

    public LocationStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public static String trailKey(UUID riderId) {
        return "rider:" + riderId + ":trail";
    }

    /**
     * Executes all 7 Redis commands in one pipeline round trip and returns raw active-order members.
     */
    @SuppressWarnings("unchecked")
    public Set<String> recordPing(UUID riderId, double lat, double lng, long pingEpochMs) {
        String id = riderId.toString();
        String trailKey = trailKey(riderId);
        String ordersKey = ActiveOrderIndex.key(riderId);
        String trailEntry = lat + "," + lng + "," + pingEpochMs;

        List<Object> results = redis.executePipelined((RedisCallback<Object>) connection -> {
            StringRedisConnection sc = (StringRedisConnection) connection;
            sc.geoAdd(GEO_KEY, new RedisGeoCommands.GeoLocation<>(id,
                    new org.springframework.data.geo.Point(lng, lat)));
            sc.zAdd(SEEN_KEY, pingEpochMs, id);
            sc.lPush(trailKey, trailEntry);
            sc.lTrim(trailKey, 0, 5);
            sc.sMembers(ordersKey);
            sc.expire(trailKey, TRAIL_TTL_SECONDS);
            sc.expire(ordersKey, ORDERS_TTL_SECONDS);
            return null;
        });

        // Find SMEMBERS result defensively (Lettuce may return 6 or 7 slots depending on Void lTrim handling).
        for (Object item : results) {
            if (item instanceof Collection<?> col) {
                Set<String> members = new HashSet<>();
                for (Object member : col) {
                    if (member != null) {
                        members.add(member.toString());
                    }
                }
                return members;
            }
        }
        return Set.of();
    }

    public long onlineCount() {
        Long count = redis.opsForZSet().zCard(SEEN_KEY);
        return count != null ? count : 0L;
    }
}
