package com.xinxi.ecom.order.service;

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Access to the {@code idempotency_keys} table (userId, key, orderId, createdAt).
 */
@Component
public class IdempotencyKeys {

    private static final String SELECT = "select order_id from idempotency_keys where user_id = ? and key = ?";
    private static final String INSERT = """
            insert into idempotency_keys (user_id, key, order_id, created_at)
            values (?, ?, ?, now())
            on conflict (user_id, key) do nothing
            """;

    private final JdbcTemplate jdbcTemplate;

    public IdempotencyKeys(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    public Optional<UUID> findOrderId(UUID userId, String key) {
        List<UUID> orderIds = jdbcTemplate.query(SELECT,
                (rs, rowNum) -> rs.getObject("order_id", UUID.class), userId, key);
        return orderIds.stream().findFirst();
    }

    /**
     * @return true when this call stored the key, false when the user already used it
     */
    public boolean insert(UUID userId, String key, UUID orderId) {
        return jdbcTemplate.update(INSERT, userId, key, orderId) == 1;
    }
}
