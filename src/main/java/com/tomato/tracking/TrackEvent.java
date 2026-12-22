package com.tomato.tracking;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;

import java.util.UUID;

/**
 * Immutable full-state tracking event.
 * Published to track:{orderId} via Redis pub/sub and stored in track:last:{orderId}.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TrackEvent(
        UUID orderId,
        String status,
        RiderSnapshot rider,
        Integer etaSeconds,
        String etaConfidence,
        long seq,
        String eventType,
        long emittedAtMs
) {
    public static TrackEvent snapshot(UUID orderId, String status, RiderSnapshot rider, Integer etaSeconds, String etaConfidence, long seq, long nowMs) {
        return new TrackEvent(orderId, status, rider, etaSeconds, etaConfidence, seq, "snapshot", nowMs);
    }

    public static TrackEvent status(UUID orderId, String status, RiderSnapshot rider, Integer etaSeconds, long seq, long nowMs) {
        return new TrackEvent(orderId, status, rider, etaSeconds, null, seq, "status", nowMs);
    }

    public static TrackEvent location(UUID orderId, String status, RiderSnapshot rider, Integer etaSeconds, long seq, long nowMs) {
        return new TrackEvent(orderId, status, rider, etaSeconds, null, seq, "location", nowMs);
    }

    public static TrackEvent eta(UUID orderId, String status, RiderSnapshot rider, Integer etaSeconds, long seq, long nowMs) {
        return new TrackEvent(orderId, status, rider, etaSeconds, null, seq, "eta", nowMs);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record RiderSnapshot(double lat, double lng, long ts) {}
}
