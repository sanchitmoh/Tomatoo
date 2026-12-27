# Tomato Live

Real-time food delivery dispatch backend built with **Java 21, Spring Boot 3, PostgreSQL 16, and Redis 7**.

**Core rule:** PostgreSQL decides; Redis suggests. Every critical invariant is enforced by database constraints as well as application code.

---

## Architecture

One modular monolith deployable with seven modules and strict ownership of tables/keys:

| Module | Owns |
| --- | --- |
| `com.tomato.common` | Error envelope, `RequestIdFilter`, HS256 JWT + BCrypt-12 auth, `Clock` seam, `RateLimitFilter`, `RetentionJob`, `InvariantService`, `TomatoMetrics` |
| `com.tomato.ordering` | `OrderStateMachine` (single CAS `UPDATE`), canonical SHA-256 idempotency, lenient order parser |
| `com.tomato.payments` | Raw-byte HMAC-SHA256 webhook verifier (±300 s window, rotation), `event_id` dedupe, outcome tracking |
| `com.tomato.fleet` | `LocationStore` (7-cmd single-RTT Redis pipeline), `ActiveOrderIndex` (sentinel `"-"`, 24 h TTL, Postgres rebuild), `OfflineSweeper` |
| `com.tomato.dispatch` | `SlotCoordinator` (single offer-end & slot-release owner), `CandidateFinder` (3→5→8 km widening, 2-min cooldown, batching bonus, surge mode), `DispatchWorker` (`SKIP LOCKED` + `LISTEN/NOTIFY`), `ExpirySweeper` (advisory lock `7001`), `SlotReconciler` |
| `com.tomato.tracking` | `TrackBus` (single owner of `track:*`, 2 h TTLs), `TrackTicketService` (60 s single-use SSE tickets), `EtaCalculator`, `SseRegistry` (bounded queue of 8, virtual thread/stream, 15 s heartbeat) |
| `com.tomato.support` | Deterministic `DelayClassifier` (9 rules), `DelayFlagJob`, caller-scoped `SupportTools`, `SupportModel` seam (OpenRouter API + template fallback), `GroundingVerifier` |
| `com.tomato.eval` | `POST /api/eval/actors` (active **only** when `EVAL_ENABLED=true`) |

---

## Quick Start

### Local (Docker Compose)

1. **Copy the environment template:**
   ```bash
   cp .env.example .env
   ```

2. **Edit `.env` and set required secrets:**
   ```bash
   # Generate a secure JWT secret (32+ bytes)
   export JWT_SECRET=$(openssl rand -base64 32)
   
   # For local testing, use a simple webhook secret
   export WEBHOOK_SECRET="whsec_local_dev"
   
   # Enable eval endpoint for simulator testing
   export EVAL_ENABLED=true
   ```

3. **Start the stack:**
   ```bash
   docker compose up --build
   ```

- OpenAPI UI: `http://localhost:8080/docs`
- Health: `http://localhost:8080/actuator/health`
- Prometheus metrics: `http://localhost:8080/actuator/prometheus`

### Environment Variables
| Variable | Required | Notes |
| --- | --- | --- |
| `DATABASE_URL` | yes | JDBC URL for PostgreSQL 16+ |
| `DATABASE_USERNAME` | no | Defaults to `tomato` |
| `DATABASE_PASSWORD` | yes | Database password |
| `REDIS_URL` | yes | Redis 7+ URL |
| `JWT_SECRET` | yes | ≥ 32 bytes (256 bits) for HS256; **NO default in code** - generate with `openssl rand -base64 32` |
| `WEBHOOK_SECRET` | yes | Comma-separated secrets for rotation; **NO default in code** - use `whsec_local_dev` for testing |
| `EVAL_ENABLED` | no | Default `false`. Enables `POST /api/eval/actors` when `true` |
| `OPENROUTER_API_KEY` | no | Blank enables deterministic template fallback |
| `OPENROUTER_MODEL` | no | Default `openai/gpt-4o-mini` (validated non-blank at startup) |
| `DISPATCH_SCHEDULERS_ENABLED` | no | Default `true`. Set to `false` only for specific tests |

**Security Note:** The application validates that `JWT_SECRET` and `WEBHOOK_SECRET` are set at startup and will fail to start if missing. Never commit actual secrets to version control - use `.env` file (already in `.gitignore`).

### Running Tests & Simulator
```bash
# Run full unit + Testcontainers Postgres 16 / Redis 7 + concurrency + load + metrics suite
./gradlew check --no-daemon

# Run load simulator against a running instance
WEBHOOK_SECRET=... node sim/simulate.mjs http://localhost:8080 200
```

---

## SSE Tracking Format

1. Exchange Bearer JWT for a single-use 60-second ticket:
   `POST /api/orders/{id}/track-ticket` → `{ "ticket": "...", "expires_in_seconds": 60 }`
2. Open the stream:
   `GET /api/orders/{id}/track?ticket=...` (or with `Authorization: Bearer <jwt>`).

Events: `snapshot`, `status`, `location`, `eta`. Each carries full current state and a monotonic `seq` ID; streams emit a `: keep-alive` comment every 15 s and a randomised `retry:` hint (3–10 s).

```json
{
  "order_id": "...",
  "status": "PICKED_UP",
  "rider": { "lat": 19.0761, "lng": 72.8777, "ts": 1766300000 },
  "eta_seconds": 540,
  "seq": 42,
  "event_type": "location"
}
```

---

## Key Design Decisions

| Gap | Decision | Why |
| --- | --- | --- |
| Order request body | Lenient reader accepting canonical shape + common aliases; server computes total | Handles minor field variations while enforcing `SUM(qty * unit_price)` |
| Money units | Integer minor units (paise) | Avoids floating-point rounding bugs |
| Accept only after payment | `ACCEPTED` returns `409 PAYMENT_REQUIRED` until `payment_status = 'PAID'` | Enforced by both state machine and DB `CHECK` constraint |
| Replayed webhook | Same `event_id`: `200 {duplicate:true}`; stale/bad sig: `401` | Providers retry on non-2xx |
| Rider offline mid-delivery | Order stays assigned; ops alert raised | Auto-reassigning a picked-up order is worse than alerting |
| Role enforcement | Inside `OrderStateMachine` SQL guards & service layer | New endpoints cannot forget checks |

---

## Three Walkthrough Answers

1. **How do you prevent double assignment?**
   Three independent layers: the `orders` row lock serializes dispatch per order; guarded compare-and-set updates (`status = 'READY' AND rider_id IS NULL`, `status = 'PENDING' AND expires_at > now()`) ensure only one accept wins; and two partial unique indexes (`one_pending_offer_per_order`, `one_accepted_offer_per_order`) plus `CHECK (reserved >= 0 AND reserved <= capacity)` make invalid states physically impossible in Postgres.

2. **What happens when a rider accepts after the timeout?**
   Accept checks `status = 'PENDING' AND expires_at > now()` using the database clock. A late accept matches zero rows and returns `409 OFFER_EXPIRED` even if the 1-second `ExpirySweeper` has not run yet. Expired offers never revive.

3. **How do location writes scale?**
   Pings never touch Postgres. Each ping is a single-RTT 7-command Redis pipeline (`GEOADD`, `ZADD`, `LPUSH`, `LTRIM`, `SMEMBERS`, 2× `EXPIRE`) overwriting in place, so memory is bounded by online rider count rather than time. If Redis is flushed, the next ping rebuilds `rider:{id}:orders` from Postgres using the `"-"` sentinel check.
