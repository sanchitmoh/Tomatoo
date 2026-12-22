package com.tomato.ordering;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public class IdempotencyRepository {

    private final JdbcTemplate jdbc;

    public IdempotencyRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<StoredKey> find(UUID customerId, String key) {
        var rows = jdbc.query(
                "SELECT request_hash, order_id FROM idempotency_keys WHERE customer_id = ? AND key = ?",
                (rs, i) -> new StoredKey(rs.getString("request_hash"), rs.getObject("order_id", UUID.class)),
                customerId, key
        );
        return rows.stream().findFirst();
    }

    public boolean tryInsert(UUID customerId, String key, String requestHash, UUID orderId) {
        int inserted = jdbc.update(
                """
                INSERT INTO idempotency_keys (customer_id, key, request_hash, order_id)
                VALUES (?, ?, ?, ?)
                ON CONFLICT (customer_id, key) DO NOTHING""",
                customerId, key, requestHash, orderId
        );
        return inserted == 1;
    }

    public record StoredKey(String requestHash, UUID orderId) {}
}
