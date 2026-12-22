package com.tomato.dispatch;

import com.tomato.common.Clock;
import com.tomato.common.IdGenerator;
import com.tomato.common.TomatoMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Component
public class DispatchWorker {

    private static final Logger log = LoggerFactory.getLogger(DispatchWorker.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final CandidateFinder candidateFinder;
    private final StringRedisTemplate redis;
    private final IdGenerator ids;
    private final Clock clock;
    private final TomatoMetrics metrics;

    public DispatchWorker(JdbcTemplate jdbc,
                          TransactionTemplate tx,
                          CandidateFinder candidateFinder,
                          StringRedisTemplate redis,
                          IdGenerator ids,
                          Clock clock,
                          TomatoMetrics metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.candidateFinder = candidateFinder;
        this.redis = redis;
        this.ids = ids;
        this.clock = clock;
        this.metrics = metrics;
    }

    /**
     * Claims and processes at most one queued dispatch job in its own transaction.
     * Returns true if a job was claimed (even if re-queued due to no candidates).
     */
    public boolean runOnce() {
        Boolean claimed = tx.execute(status -> {
            List<JobRow> jobs = jdbc.query(
                    """
                    SELECT id, order_id, attempt FROM dispatch_jobs
                    WHERE status = 'QUEUED' AND run_at <= now()
                    ORDER BY run_at
                    FOR UPDATE SKIP LOCKED
                    LIMIT 1""",
                    (rs, i) -> new JobRow(
                            rs.getLong("id"),
                            rs.getObject("order_id", UUID.class),
                            rs.getInt("attempt")
                    )
            );
            if (jobs.isEmpty()) {
                return false;
            }
            JobRow job = jobs.getFirst();

            List<OrderRow> orders = jdbc.query(
                    """
                    SELECT status, rider_id, pickup_lat, pickup_lng, ready_at
                    FROM orders WHERE id = ? FOR UPDATE""",
                    (rs, i) -> new OrderRow(
                            rs.getString("status"),
                            rs.getObject("rider_id", UUID.class),
                            rs.getDouble("pickup_lat"),
                            rs.getDouble("pickup_lng"),
                            rs.getTimestamp("ready_at")
                    ),
                    job.orderId()
            );

            if (orders.isEmpty()) {
                markDone(job.id());
                return true;
            }
            OrderRow order = orders.getFirst();
            if (!"READY".equals(order.status()) || order.riderId() != null) {
                markDone(job.id());
                return true;
            }

            Integer pendingOffers = jdbc.queryForObject(
                    "SELECT count(*) FROM offers WHERE order_id = ? AND status = 'PENDING'",
                    Integer.class, job.orderId()
            );
            if (pendingOffers != null && pendingOffers > 0) {
                markDone(job.id());
                return true;
            }

            Instant readyAt = order.readyAt() != null ? order.readyAt().toInstant() : clock.now();
            List<CandidateFinder.Candidate> candidates = candidateFinder.findCandidates(
                    job.orderId(), order.pickupLat(), order.pickupLng(), readyAt
            );

            for (CandidateFinder.Candidate candidate : candidates) {
                int reserved = jdbc.update(
                        "UPDATE riders SET reserved = reserved + 1 WHERE id = ? AND reserved < capacity",
                        candidate.riderId()
                );
                if (reserved == 0) {
                    continue;
                }
                UUID offerId = ids.newId();
                jdbc.update(
                        """
                        INSERT INTO offers (id, order_id, rider_id, status, distance_m, expires_at)
                        VALUES (?, ?, ?, 'PENDING', ?, now() + interval '30 seconds')""",
                        offerId, job.orderId(), candidate.riderId(), candidate.distanceMeters()
                );
                // Mark job DONE inside the transaction before commit.
                markDone(job.id());

                metrics.dispatchReadyToOfferTimer.record(Duration.between(readyAt, clock.now()).abs());

                UUID riderId = candidate.riderId();
                UUID orderId = job.orderId();
                afterCommit(() -> redis.convertAndSend(
                        "rider:" + riderId + ":feed",
                        "{\"type\":\"new_offer\",\"offer_id\":\"" + offerId + "\",\"order_id\":\"" + orderId + "\"}"
                ));
                return true;
            }

            // No candidate found: keep QUEUED with capped exponential backoff.
            int nextAttempt = job.attempt() + 1;
            int delaySeconds = nextAttempt >= 20 ? 30 : Math.min(1 << Math.min(nextAttempt, 4), 10);
            if (nextAttempt >= 20) {
                log.warn("OPS_ALERT order_unassigned order_id={} attempt={}", job.orderId(), nextAttempt);
            }
            jdbc.update(
                    "UPDATE dispatch_jobs SET attempt = ?, run_at = now() + make_interval(secs => ?) WHERE id = ?",
                    nextAttempt, delaySeconds, job.id()
            );
            return true;
        });

        updateUnassignedGauge();
        return Boolean.TRUE.equals(claimed);
    }

    private void markDone(long jobId) {
        jdbc.update("UPDATE dispatch_jobs SET status = 'DONE' WHERE id = ?", jobId);
    }

    private void updateUnassignedGauge() {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM orders WHERE status = 'READY' AND rider_id IS NULL",
                Long.class
        );
        metrics.setOrdersReadyUnassigned(count != null ? count : 0L);
    }

    private void afterCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    try {
                        action.run();
                    } catch (Exception ex) {
                        log.warn("afterCommit notification failed: {}", ex.getMessage());
                    }
                }
            });
        } else {
            action.run();
        }
    }

    private record JobRow(long id, UUID orderId, int attempt) {}

    private record OrderRow(String status, UUID riderId, double pickupLat, double pickupLng, Timestamp readyAt) {}
}
