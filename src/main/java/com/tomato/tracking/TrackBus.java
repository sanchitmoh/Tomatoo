package com.tomato.tracking;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.Clock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

/**
 * Single owner of track:{orderId}, track:last:{orderId} (TTL 2h), track:seq:{orderId} (TTL 2h refreshed on INCR).
 * All Redis writes to track:* go through TrackBus; other modules call its publish methods.
 */
@Service
public class TrackBus {

    private static final Logger log = LoggerFactory.getLogger(TrackBus.class);
    private static final Duration TRACK_TTL = Duration.ofHours(2);

    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public TrackBus(StringRedisTemplate redis, ObjectMapper objectMapper, Clock clock) {
        this.redis = redis;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    /**
     * Publish a status transition event (from OrderStateMachine afterCommit).
     */
    public void publishStatus(UUID orderId, String status, UUID riderId) {
        try {
            TrackEvent.RiderSnapshot rider = null;
            if (riderId != null) {
                // Try to get rider position, but don't fail if unavailable
                rider = getRiderPosition(riderId).orElse(null);
            }
            long seq = incrementSeq(orderId);
            long nowMs = clock.now().toEpochMilli();
            Integer eta = null; // Status events don't recompute ETA; location events do
            TrackEvent event = TrackEvent.status(orderId, status, rider, eta, seq, nowMs);
            publishEvent(orderId, event);
        } catch (Exception e) {
            log.warn("Failed to publish status event for order {}: {}", orderId, e.getMessage());
        }
    }

    /**
     * Publish assignment event (from OfferService.accept afterCommit).
     */
    public void publishAssigned(UUID orderId, UUID riderId) {
        try {
            TrackEvent.RiderSnapshot rider = getRiderPosition(riderId).orElse(null);
            long seq = incrementSeq(orderId);
            long nowMs = clock.now().toEpochMilli();
            TrackEvent event = TrackEvent.status(orderId, "READY", rider, null, seq, nowMs);
            publishEvent(orderId, event);
        } catch (Exception e) {
            log.warn("Failed to publish assigned event for order {}: {}", orderId, e.getMessage());
        }
    }

    /**
     * Publish location and/or eta events (from LocationService.ingestPing for each active order).
     */
    public void publishLocation(UUID orderId, String status, UUID riderId, double riderLat, double riderLng, long riderTs,
                                 Integer etaSeconds, boolean emitEta) {
        try {
            TrackEvent.RiderSnapshot rider = new TrackEvent.RiderSnapshot(riderLat, riderLng, riderTs);
            long seq = incrementSeq(orderId);
            long nowMs = clock.now().toEpochMilli();
            TrackEvent locationEvent = TrackEvent.location(orderId, status, rider, etaSeconds, seq, nowMs);
            publishEvent(orderId, locationEvent);

            if (emitEta) {
                long etaSeq = incrementSeq(orderId);
                TrackEvent etaEvent = TrackEvent.eta(orderId, status, rider, etaSeconds, etaSeq, nowMs);
                publishEvent(orderId, etaEvent);
            }
        } catch (Exception e) {
            log.warn("Failed to publish location event for order {}: {}", orderId, e.getMessage());
        }
    }

    /**
     * Load last event for an order (used by LocationService for self-healing and by SseRegistry for snapshot).
     */
    public Optional<TrackEvent> lastEvent(UUID orderId) {
        try {
            String json = redis.opsForValue().get("track:last:" + orderId);
            if (json == null) {
                return Optional.empty();
            }
            return Optional.of(objectMapper.readValue(json, TrackEvent.class));
        } catch (Exception e) {
            log.warn("Failed to read last event for order {}: {}", orderId, e.getMessage());
            return Optional.empty();
        }
    }

    private void publishEvent(UUID orderId, TrackEvent event) {
        try {
            String json = objectMapper.writeValueAsString(event);
            redis.convertAndSend("track:" + orderId, json);
            redis.opsForValue().set("track:last:" + orderId, json, TRACK_TTL);
        } catch (JsonProcessingException e) {
            log.error("Failed to serialize track event for order {}: {}", orderId, e.getMessage());
        }
    }

    private long incrementSeq(UUID orderId) {
        String key = "track:seq:" + orderId;
        Long seq = redis.opsForValue().increment(key);
        if (seq == null) {
            seq = 1L;
        }
        // Refresh TTL on every increment
        redis.expire(key, TRACK_TTL);
        return seq;
    }

    private Optional<TrackEvent.RiderSnapshot> getRiderPosition(UUID riderId) {
        try {
            var geoPos = redis.opsForGeo().position("geo:riders", riderId.toString());
            if (geoPos == null || geoPos.isEmpty() || geoPos.get(0) == null) {
                return Optional.empty();
            }
            var point = geoPos.get(0);
            Long ts = redis.opsForZSet().score("riders:seen", riderId.toString()).longValue();
            return Optional.of(new TrackEvent.RiderSnapshot(point.getY(), point.getX(), ts));
        } catch (Exception e) {
            return Optional.empty();
        }
    }
}
