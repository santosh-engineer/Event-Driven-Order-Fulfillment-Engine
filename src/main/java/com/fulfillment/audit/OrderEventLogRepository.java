package com.fulfillment.audit;

import com.fulfillment.domain.OrderStatus;
import java.util.List;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Append-only repository for {@code order_event_logs}.
 * Database triggers reject UPDATE, DELETE, and TRUNCATE.
 */
@Repository
public class OrderEventLogRepository {

    private final JdbcClient jdbcClient;

    public OrderEventLogRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public void append(
            UUID orderId,
            String eventType,
            OrderStatus fromStatus,
            OrderStatus toStatus,
            String actor,
            String detailsJson) {
        String safeJson = (detailsJson == null || detailsJson.isBlank()) ? "{}" : detailsJson;
        jdbcClient.sql("""
                INSERT INTO order_event_logs (order_id, event_type, from_status, to_status, actor, details)
                VALUES (:orderId, :eventType, :fromStatus, :toStatus, :actor, CAST(:details AS jsonb))
                """)
            .param("orderId", orderId)
            .param("eventType", eventType)
            .param("fromStatus", fromStatus != null ? fromStatus.name() : null)
            .param("toStatus", toStatus.name())
            .param("actor", actor)
            .param("details", safeJson)
            .update();
    }

    public List<OrderEventLogEntry> findByOrderId(UUID orderId) {
        return jdbcClient.sql("""
                SELECT id, order_id, event_type, from_status, to_status, actor, details::text AS details_json, created_at
                FROM order_event_logs
                WHERE order_id = :orderId
                ORDER BY id ASC
                """)
            .param("orderId", orderId)
            .query((rs, rowNum) -> {
                String from = rs.getString("from_status");
                return new OrderEventLogEntry(
                    rs.getLong("id"),
                    rs.getObject("order_id", UUID.class),
                    rs.getString("event_type"),
                    from != null ? OrderStatus.valueOf(from) : null,
                    OrderStatus.valueOf(rs.getString("to_status")),
                    rs.getString("actor"),
                    rs.getString("details_json"),
                    rs.getTimestamp("created_at").toInstant()
                );
            })
            .list();
    }
}
