package com.tomato.common;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
public class InvariantService {

    private final JdbcTemplate jdbc;

    public InvariantService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public InvariantReport checkAll() {
        return jdbc.queryForObject("""
                SELECT
                  (SELECT count(*) FROM (
                    SELECT order_id FROM offers WHERE status = 'PENDING'
                    GROUP BY order_id HAVING count(*) > 1
                  ) p) AS pending_over_one,
                  (SELECT count(*) FROM (
                    SELECT order_id FROM offers WHERE status IN ('ACCEPTED', 'COMPLETED')
                    GROUP BY order_id HAVING count(*) > 1
                  ) a) AS accepted_over_one,
                  (SELECT count(*) FROM riders WHERE reserved < 0 OR reserved > capacity) AS rider_over_capacity,
                  (SELECT count(*) FROM orders
                    WHERE status IN ('ACCEPTED','READY','PICKED_UP','DELIVERED')
                      AND payment_status <> 'PAID') AS unpaid_progressed_orders,
                  (SELECT count(*) FROM riders r
                    LEFT JOIN (
                      SELECT rider_id, count(*) AS live_slots
                      FROM offers
                      WHERE status IN ('PENDING', 'ACCEPTED')
                      GROUP BY rider_id
                    ) o ON o.rider_id = r.id
                    WHERE r.reserved <> COALESCE(o.live_slots, 0)) AS slot_drift""",
                (rs, i) -> new InvariantReport(
                        rs.getLong("pending_over_one"),
                        rs.getLong("accepted_over_one"),
                        rs.getLong("rider_over_capacity"),
                        rs.getLong("unpaid_progressed_orders"),
                        rs.getLong("slot_drift")
                ));
    }

    public record InvariantReport(
            long pendingOffersOverOne,
            long acceptedOffersOverOne,
            long riderOverCapacity,
            long unpaidProgressedOrders,
            long slotDrift
    ) {
        public boolean allZero() {
            return pendingOffersOverOne == 0
                    && acceptedOffersOverOne == 0
                    && riderOverCapacity == 0
                    && unpaidProgressedOrders == 0
                    && slotDrift == 0;
        }
    }
}
