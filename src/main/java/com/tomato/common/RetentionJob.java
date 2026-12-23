package com.tomato.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Nightly retention job (Section 12):
 * - Deletes DONE dispatch_jobs and idempotency_keys older than 7 days.
 * - Moves offers older than 90 days to offers_archive ONLY when status NOT IN ('PENDING','ACCEPTED').
 * - Moves order_events older than 90 days to order_events_archive ONLY for DELIVERED/CANCELLED orders.
 */
@Component
public class RetentionJob {

    private static final Logger log = LoggerFactory.getLogger(RetentionJob.class);

    private final JdbcTemplate jdbc;

    public RetentionJob(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Scheduled(cron = "0 0 3 * * *")
    @Transactional
    public RetentionReport runRetention() {
        int jobsDeleted = jdbc.update(
                "DELETE FROM dispatch_jobs WHERE status = 'DONE' AND run_at < now() - interval '7 days'");
        int keysDeleted = jdbc.update(
                "DELETE FROM idempotency_keys WHERE created_at < now() - interval '7 days'");
        int offersArchived = jdbc.update("""
                WITH moved AS (
                  DELETE FROM offers
                  WHERE created_at < now() - interval '90 days'
                    AND status NOT IN ('PENDING', 'ACCEPTED')
                  RETURNING id, order_id, rider_id, status, distance_m, created_at, expires_at, responded_at
                )
                INSERT INTO offers_archive (id, order_id, rider_id, status, distance_m, created_at, expires_at, responded_at)
                SELECT id, order_id, rider_id, status, distance_m, created_at, expires_at, responded_at FROM moved""");
        int eventsArchived = jdbc.update("""
                WITH moved AS (
                  DELETE FROM order_events e
                  USING orders o
                  WHERE e.order_id = o.id
                    AND o.status IN ('DELIVERED', 'CANCELLED')
                    AND e.at < now() - interval '90 days'
                  RETURNING e.id, e.order_id, e.type, e.actor, e.data, e.at
                )
                INSERT INTO order_events_archive (id, order_id, type, actor, data, at)
                SELECT id, order_id, type, actor, data, at FROM moved""");

        var report = new RetentionReport(jobsDeleted, keysDeleted, offersArchived, eventsArchived);
        log.info("Retention completed: {}", report);
        return report;
    }

    public record RetentionReport(int jobsDeleted, int keysDeleted, int offersArchived, int eventsArchived) {}
}
