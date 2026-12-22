package com.tomato.dispatch;

import com.tomato.common.TomatoMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Compares riders.reserved against live offers (PENDING or ACCEPTED — never COMPLETED).
 * Sets slot_drift gauge and corrects any drift.
 */
@Component
public class SlotReconciler {

    private static final Logger log = LoggerFactory.getLogger(SlotReconciler.class);

    private final JdbcTemplate jdbc;
    private final TomatoMetrics metrics;

    public SlotReconciler(JdbcTemplate jdbc, TomatoMetrics metrics) {
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    @Scheduled(fixedDelay = 60_000)
    @Transactional
    public int reconcile() {
        var drifted = jdbc.query(
                """
                SELECT r.id, r.reserved, COALESCE(o.live_slots, 0) AS expected
                FROM riders r
                LEFT JOIN (
                  SELECT rider_id, count(*) AS live_slots
                  FROM offers
                  WHERE status IN ('PENDING', 'ACCEPTED')
                  GROUP BY rider_id
                ) o ON o.rider_id = r.id
                WHERE r.reserved <> COALESCE(o.live_slots, 0)""",
                (rs, i) -> new Object[]{
                        rs.getObject("id"),
                        rs.getInt("reserved"),
                        rs.getInt("expected")
                }
        );

        metrics.setSlotDrift(drifted.size());
        for (Object[] row : drifted) {
            log.warn("OPS_ALERT slot_drift rider_id={} reserved={} expected={}", row[0], row[1], row[2]);
            jdbc.update("UPDATE riders SET reserved = ? WHERE id = ?", row[2], row[0]);
        }
        return drifted.size();
    }
}
