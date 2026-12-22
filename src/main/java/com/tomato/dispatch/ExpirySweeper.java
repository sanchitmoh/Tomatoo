package com.tomato.dispatch;

import com.tomato.common.TomatoMetrics;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Atomic expiry sweeper safe across multiple app instances:
 * acquires pg_try_advisory_xact_lock(7001), skips locked offers via SKIP LOCKED,
 * frees rider slots in one bulk update, re-queues dispatch_jobs, and notifies only if rows > 0.
 */
@Component
public class ExpirySweeper {

    private static final long ADVISORY_LOCK_KEY = 7001L;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TomatoMetrics metrics;

    public ExpirySweeper(JdbcTemplate jdbc, TransactionTemplate tx, TomatoMetrics metrics) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelay = 1_000)
    public int scheduledSweep() {
        return sweepOnce();
    }

    public int sweepOnce() {
        Integer expired = tx.execute(status -> {
            Boolean locked = jdbc.queryForObject("SELECT pg_try_advisory_xact_lock(?)", Boolean.class, ADVISORY_LOCK_KEY);
            if (!Boolean.TRUE.equals(locked)) {
                return 0;
            }
            Integer count = jdbc.queryForObject("""
                    WITH picked AS (
                      SELECT id FROM offers
                      WHERE status = 'PENDING' AND expires_at <= now()
                      ORDER BY id
                      FOR UPDATE SKIP LOCKED
                      LIMIT 200
                    ),
                    expired AS (
                      UPDATE offers o
                      SET status = 'EXPIRED', responded_at = now()
                      FROM picked WHERE o.id = picked.id
                      RETURNING o.order_id, o.rider_id
                    ),
                    freed AS (
                      UPDATE riders r
                      SET reserved = r.reserved - c.n
                      FROM (SELECT rider_id, count(*) AS n FROM expired GROUP BY rider_id) c
                      WHERE r.id = c.rider_id
                    ),
                    queued AS (
                      INSERT INTO dispatch_jobs (order_id, status)
                      SELECT DISTINCT order_id, 'QUEUED' FROM expired
                      ON CONFLICT (order_id) WHERE status = 'QUEUED' DO NOTHING
                    )
                    SELECT count(*) FROM expired""", Integer.class);
            int n = count != null ? count : 0;
            if (n > 0) {
                jdbc.queryForObject("SELECT pg_notify('dispatch', '')", Object.class);
                metrics.offerCounter("expired").increment(n);
            }
            return n;
        });
        return expired != null ? expired : 0;
    }
}
