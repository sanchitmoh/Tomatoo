# Phase 4 Implementation Plan — Live Tracking, `TrackBus`, SSE Gateway & ETA

**Goal:** Implement the `com.tomato.tracking` module matching Sections 4, 6, 9, and 11 of [Tomato Live HLD, LLD and business logic.md](file:///c:/Project/Tomato%20Live%20HLD,%20LLD%20and%20business%20logic.md) — single-owner Redis track keys with TTLs, 60-second single-use SSE tickets, non-blocking per-stream virtual-thread SSE fan-out, and dynamic smoothed ETA.

> [!NOTE]
> No database migration (`V2`) is needed. All tracking state lives in Redis (`track:*`, `track:last:*`, `track:seq:*`, `track:ticket:*`) and is rebuilt from Postgres on cache miss.

---

## 1. Module Layout & Responsibilities

```text
src/main/java/com/tomato/
  tracking/
    TrackEvent.java           # Immutable full-state event (orderId, status, rider{lat,lng,ts}, etaSeconds, etaConfidence, seq, eventType, emittedAtMs)
    TrackBus.java             # SINGLE OWNER of track:{orderId}, track:last:{orderId} (TTL 2h), track:seq:{orderId} (TTL 2h refreshed on INCR)
    TrackTicketService.java   # Issues & atomically consumes (GETDEL) 60s single-use SSE tickets (no JWT in URLs!)
    EtaCalculator.java        # Haversine * 1.35, speed from rider trail clamped [2.5, 9.0] m/s (default 5.0), EMA 0.7/0.3, 15s delta check
    SseRegistry.java          # Manages orderId -> Set<StreamSlot>; bounded queue (size 8, drop-oldest), 1 virtual thread/stream, 15s heartbeat
    TrackListenerConfig.java  # Single RedisMessageListenerContainer subscribing to pattern track:* -> SseRegistry.dispatch(...)
    TrackController.java      # POST /api/orders/{id}/track-ticket, GET /api/orders/{id}/track (Bearer OR ?ticket=)
```

### Cross-Module Wiring (strictly `afterCommit` / outside DB tx)
- **`OrderStateMachine`:** on every successful transition, `afterCommit` calls `trackBus.publishStatus(orderId, to, riderId)`.
- **`OfferService.accept`:** `afterCommit` calls `trackBus.publishAssigned(orderId, riderId)`.
- **`LocationService.ingestPing`:** for each active order ID returned by `ActiveOrderIndex`, checks `trackBus.lastEvent(orderId)` — if `DELIVERED` or `CANCELLED`, skips and calls `activeOrderIndex.remove(riderId, orderId)` (self-healing a raced rebuild); otherwise computes ETA via `EtaCalculator` and publishes `location` (and `eta` when delta ≥ 15 s) via `TrackBus`.

### Key Production Guarantees
1. **Single-use SSE tickets (no long-lived JWT in URL):**
   - `POST /api/orders/{id}/track-ticket` (Bearer auth, owner customer or admin only, `404` for foreign orders) generates a random UUID ticket, stores `track:ticket:{ticket} = orderId:userId:role` with **60 s TTL**, returns `{ ticket, expires_in_seconds: 60 }`.
   - `GET /api/orders/{id}/track` accepts either `Authorization: Bearer <jwt>` OR `?ticket=<ticket>`. Ticket is consumed atomically via `GETDEL` and must match `orderId` (`401 UNAUTHENTICATED` on missing/expired/reused/wrong-order ticket).
2. **Non-blocking fan-out:**
   - The single Redis `PSUBSCRIBE track:*` listener thread **never** calls `emitter.send()`.
   - Each connected stream has a bounded `ArrayBlockingQueue<>(8)` (drop-oldest on full — safe because every event carries full state) drained by its own virtual thread.
   - Emitters are always removed on `onCompletion`, `onTimeout`, and `onError`, and `sse_connections` gauge stays exact.
   - Streams close automatically after delivering `DELIVERED` or `CANCELLED`.
3. **Heartbeat & reconnect:**
   - Sends `: keep-alive` SSE comment every 15 s and randomised `retry:` (3–10 s) hint on connect to prevent deploy reconnect storms.
4. **ETA formula (Section 9):**
   - Assigned, not picked up: `1.35 * d(rider, pickup) / v + 120 + 1.35 * d(pickup, drop) / v`.
   - `PICKED_UP`: `1.35 * d(rider, drop) / v`.
   - Unassigned: `max(0, 900 - elapsedSinceAccepted) + 120 + 1.35 * d(pickup, drop) / 5.0` (`eta_confidence: "low"`).
   - `DELIVERED` / `CANCELLED`: `0`.
   - Speed `v`: average over last ≤ 6 trail points, clamped `[2.5, 9.0]` m/s, default `5.0` m/s.
   - Smoothed: `max(0, 0.7 * newEta + 0.3 * (prevEta - elapsed))`.
5. **Security update (`SecurityConfig`):**
   - Permit `GET /api/orders/*/track` at the filter level **only** so `?ticket=` requests reach `TrackController`, where either Bearer auth **or** single-use ticket is strictly enforced (`401` otherwise).

---

## 2. Rigorous Phase 4 Test Matrix

### A. Unit Tests (fast, no Docker)
| Test | What It Proves |
| --- | --- |
| `EtaCalculatorTest` | Haversine distance accuracy; all 4 lifecycle stage formulas; trail speed clamped `[2.5, 9.0]` m/s + default `5.0`; EMA smoothing shrinks smoothly without going negative; 15 s emit threshold. |
| `SseRegistryTest` | Bounded queue (8) drops oldest under flood without blocking caller; slow stream never blocks fast stream; completion/error removes stream and updates `sse_connections` gauge. |

### B. Integration Tests (`Testcontainers`)
| Test | What It Proves |
| --- | --- |
| `TrackTicketIT` | Owner/admin gets 60 s ticket (`200`); foreign customer gets `404`; ticket works once on `GET /api/orders/{id}/track`; reusing same ticket returns `401`; using ticket for another order returns `401`. |
| `TrackingStreamIT` | Connecting sends immediate `snapshot` with `seq` & `retry:`; rider ping publishes `location` event with rider coords & ETA; `OrderStateMachine` transition publishes `status` event and closes stream on `DELIVERED`; `track:last:*` and `track:seq:*` both carry TTL ≤ 7200 s. |
| `SelfHealingPingIT` | Stale order left in `rider:{id}:orders` whose `track:last` is `DELIVERED` is skipped and removed on next ping. |
| `TrackLatencyAndMetricsIT` | Measures ping-to-SSE delivery lag (**< 1 s**, typically < 50 ms) and verifies `sse_connections` and `sse_event_lag_seconds` update in `/actuator/prometheus`. |

---

## 3. Exit Criteria

```powershell
.\gradlew.bat check --no-daemon
```
1. All Phase 1–3 tests (59) + all Phase 4 tests pass (`0` failures).
2. `InvariantService.checkAll()` is all zeros after every IT.
3. No long-lived JWT appears in SSE URLs; `track:*` keys all carry TTLs.
4. Ping-to-SSE lag well under 1 s verified.
