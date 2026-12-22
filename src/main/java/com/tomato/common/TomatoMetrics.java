package com.tomato.common;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Registers the vital-few metrics defined in Section 11 of the HLD/LLD.
 */
@Component
public class TomatoMetrics {

    private final MeterRegistry registry;
    private final AtomicLong ordersReadyUnassigned = new AtomicLong(0);
    private final AtomicLong slotDrift = new AtomicLong(0);
    private final AtomicLong ridersOnline = new AtomicLong(0);
    private final AtomicLong sseConnections = new AtomicLong(0);

    public final Timer dispatchReadyToOfferTimer;
    public final Timer pingIngestTimer;
    public final Timer sseEventLagTimer;

    public TomatoMetrics(MeterRegistry registry) {
        this.registry = registry;

        Gauge.builder("orders_ready_unassigned", ordersReadyUnassigned, AtomicLong::get)
                .description("Current count of READY orders with no assigned rider")
                .register(registry);
        Gauge.builder("slot_drift", slotDrift, AtomicLong::get)
                .description("Count of riders whose reserved slot count diverges from live offers")
                .register(registry);
        Gauge.builder("riders_online", ridersOnline, AtomicLong::get)
                .description("Current count of online riders")
                .register(registry);
        Gauge.builder("sse_connections", sseConnections, AtomicLong::get)
                .description("Active SSE tracking connections on this instance")
                .register(registry);

        this.dispatchReadyToOfferTimer = Timer.builder("dispatch_ready_to_offer_seconds")
                .description("Latency from order READY transition to offer created")
                .publishPercentileHistogram()
                .register(registry);
        this.pingIngestTimer = Timer.builder("ping_ingest_seconds")
                .description("Latency of rider location ping ingest")
                .publishPercentileHistogram()
                .register(registry);
        this.sseEventLagTimer = Timer.builder("sse_event_lag_seconds")
                .description("Lag from event publish to SSE write")
                .publishPercentileHistogram()
                .register(registry);

        // Pre-register tagged counters so Prometheus scrape exposes them from boot.
        offerCounter("accepted");
        offerCounter("declined");
        offerCounter("expired");
        webhookCounter("paid");
        webhookCounter("duplicate");
        webhookCounter("bad_signature");
        webhookCounter("mismatch");
    }

    public Counter offerCounter(String outcome) {
        return Counter.builder("offers_total")
                .tag("outcome", outcome)
                .description("Total offers by terminal outcome")
                .register(registry);
    }

    public Counter webhookCounter(String result) {
        return Counter.builder("webhook_total")
                .tag("result", result)
                .description("Total payment webhooks by processing result")
                .register(registry);
    }

    public void setOrdersReadyUnassigned(long count) {
        ordersReadyUnassigned.set(count);
    }

    public void setSlotDrift(long drift) {
        slotDrift.set(drift);
    }

    public void setRidersOnline(long count) {
        ridersOnline.set(count);
    }

    public void setSseConnections(long count) {
        sseConnections.set(count);
    }
}
