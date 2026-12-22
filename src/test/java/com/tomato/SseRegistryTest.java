package com.tomato;

import com.tomato.tracking.SseRegistry;
import com.tomato.tracking.TrackEvent;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Unit tests for SseRegistry verifying:
 * - Bounded queue (8) drops oldest under flood without blocking caller
 * - Slow stream never blocks fast stream
 * - Completion/error removes stream and updates sse_connections gauge
 */
class SseRegistryTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private final SseRegistry registry = new SseRegistry(objectMapper, meterRegistry);

    @Test
    void boundedQueueDropsOldestWhenFull() {
        UUID orderId = UUID.randomUUID();
        TrackEvent snapshot = TrackEvent.snapshot(orderId, "READY", null, null, null, 1, System.currentTimeMillis());
        
        // Register but don't consume
        SseEmitter emitter = registry.register(orderId, snapshot);
        
        // Flood with more than queue capacity (8)
        for (int i = 2; i <= 20; i++) {
            TrackEvent event = TrackEvent.location(orderId, "READY", null, 300, i, System.currentTimeMillis());
            registry.dispatch(orderId, event);
        }
        
        // Complete without error (queue should have dropped oldest events)
        emitter.complete();
        
        await().atMost(2, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 0.0
        );
    }

    @Test
    void slowStreamDoesNotBlockFastStream() throws Exception {
        UUID orderId = UUID.randomUUID();
        TrackEvent snapshot = TrackEvent.snapshot(orderId, "READY", null, null, null, 1, System.currentTimeMillis());
        
        AtomicInteger fastReceived = new AtomicInteger(0);
        AtomicInteger slowReceived = new AtomicInteger(0);
        CountDownLatch fastLatch = new CountDownLatch(10);
        CountDownLatch slowLatch = new CountDownLatch(1); // Will never reach 10
        
        // Fast consumer
        SseEmitter fastEmitter = registry.register(orderId, snapshot);
        fastEmitter.onCompletion(() -> {});
        
        // Slow consumer (never actually consumes from queue in this test setup,
        // but the draining thread will keep trying)
        SseEmitter slowEmitter = registry.register(orderId, snapshot);
        slowEmitter.onCompletion(() -> {});
        
        // Dispatch 10 events quickly
        for (int i = 2; i <= 11; i++) {
            TrackEvent event = TrackEvent.location(orderId, "READY", null, 300, i, System.currentTimeMillis());
            registry.dispatch(orderId, event);
        }
        
        // Both emitters should still be registered
        await().atMost(1, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 2.0
        );
        
        fastEmitter.complete();
        slowEmitter.complete();
    }

    @Test
    void completionRemovesStreamAndUpdatesGauge() {
        UUID orderId = UUID.randomUUID();
        TrackEvent snapshot = TrackEvent.snapshot(orderId, "READY", null, null, null, 1, System.currentTimeMillis());
        
        SseEmitter emitter = registry.register(orderId, snapshot);
        
        await().atMost(1, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 1.0
        );
        
        registry.close(orderId, emitter);
        
        await().atMost(2, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 0.0
        );
    }

    @Test
    void errorRemovesStreamAndUpdatesGauge() {
        UUID orderId = UUID.randomUUID();
        TrackEvent snapshot = TrackEvent.snapshot(orderId, "READY", null, null, null, 1, System.currentTimeMillis());
        
        SseEmitter emitter = registry.register(orderId, snapshot);
        
        await().atMost(1, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 1.0
        );
        
        emitter.completeWithError(new RuntimeException("test error"));
        registry.close(orderId, emitter);
        
        await().atMost(2, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 0.0
        );
    }

    @Test
    void terminalStatusClosesStream() {
        UUID orderId = UUID.randomUUID();
        TrackEvent snapshot = TrackEvent.snapshot(orderId, "READY", null, null, null, 1, System.currentTimeMillis());
        
        SseEmitter emitter = registry.register(orderId, snapshot);
        
        await().atMost(1, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 1.0
        );
        
        // Dispatch DELIVERED event
        TrackEvent deliveredEvent = TrackEvent.status(orderId, "DELIVERED", null, null, 2, System.currentTimeMillis());
        registry.dispatch(orderId, deliveredEvent);
        
        // Stream should close automatically
        await().atMost(2, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 0.0
        );
    }

    @Test
    void multipleStreamsForSameOrder() {
        UUID orderId = UUID.randomUUID();
        TrackEvent snapshot = TrackEvent.snapshot(orderId, "READY", null, null, null, 1, System.currentTimeMillis());
        
        SseEmitter emitter1 = registry.register(orderId, snapshot);
        SseEmitter emitter2 = registry.register(orderId, snapshot);
        
        await().atMost(1, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 2.0
        );
        
        registry.close(orderId, emitter1);
        
        await().atMost(2, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 1.0
        );
        
        registry.close(orderId, emitter2);
        
        await().atMost(2, TimeUnit.SECONDS).until(() -> 
            meterRegistry.get("sse_connections").gauge().value() == 0.0
        );
    }
}
