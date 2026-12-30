package com.fulfillment.order;

import com.fulfillment.domain.OrderStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class OrderRepository {

    private final JdbcClient jdbcClient;

    public OrderRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    /**
     * Sets a transaction-local PostgreSQL {@code lock_timeout}.
     * Call at the start of any transaction that acquires row locks.
     */
    public void setLocalLockTimeout(int lockTimeoutMs) {
        if (lockTimeoutMs <= 0) {
            throw new IllegalArgumentException("lockTimeoutMs must be > 0");
        }
        jdbcClient.sql("SET LOCAL lock_timeout = '" + lockTimeoutMs + "ms'").update();
    }

    public Optional<OrderRecord> findById(UUID orderId) {
        return jdbcClient.sql("""
                SELECT id, customer_id, idempotency_key, request_hash, status, total_paise,
                       payment_ref, failure_reason, expires_at, created_at, updated_at
                FROM orders
                WHERE id = :id
                """)
            .param("id", orderId)
            .query(this::mapOrder)
            .optional();
    }

    public Optional<OrderRecord> lockById(UUID orderId) {
        return jdbcClient.sql("""
                SELECT id, customer_id, idempotency_key, request_hash, status, total_paise,
                       payment_ref, failure_reason, expires_at, created_at, updated_at
                FROM orders
                WHERE id = :id
                FOR UPDATE
                """)
            .param("id", orderId)
            .query(this::mapOrder)
            .optional();
    }

    public Optional<OrderRecord> findByPaymentRef(String paymentRef) {
        return jdbcClient.sql("""
                SELECT id, customer_id, idempotency_key, request_hash, status, total_paise,
                       payment_ref, failure_reason, expires_at, created_at, updated_at
                FROM orders
                WHERE payment_ref = :paymentRef
                """)
            .param("paymentRef", paymentRef)
            .query(this::mapOrder)
            .optional();
    }

    public Optional<OrderRecord> findByCustomerAndIdempotencyKey(String customerId, String idempotencyKey) {
        return jdbcClient.sql("""
                SELECT id, customer_id, idempotency_key, request_hash, status, total_paise,
                       payment_ref, failure_reason, expires_at, created_at, updated_at
                FROM orders
                WHERE customer_id = :customerId
                  AND idempotency_key = :idempotencyKey
                """)
            .param("customerId", customerId)
            .param("idempotencyKey", idempotencyKey)
            .query(this::mapOrder)
            .optional();
    }

    public List<OrderRecord> findAll(OrderStatus statusFilter, int limit, int offset) {
        if (statusFilter != null) {
            return jdbcClient.sql("""
                    SELECT id, customer_id, idempotency_key, request_hash, status, total_paise,
                           payment_ref, failure_reason, expires_at, created_at, updated_at
                    FROM orders
                    WHERE status = :status
                    ORDER BY created_at DESC
                    LIMIT :limit OFFSET :offset
                    """)
                .param("status", statusFilter.name())
                .param("limit", limit)
                .param("offset", offset)
                .query(this::mapOrder)
                .list();
        }
        return jdbcClient.sql("""
                SELECT id, customer_id, idempotency_key, request_hash, status, total_paise,
                       payment_ref, failure_reason, expires_at, created_at, updated_at
                FROM orders
                ORDER BY created_at DESC
                LIMIT :limit OFFSET :offset
                """)
            .param("limit", limit)
            .param("offset", offset)
            .query(this::mapOrder)
            .list();
    }

    public void insertOrder(
            UUID id,
            String customerId,
            String idempotencyKey,
            String requestHash,
            OrderStatus status,
            long totalPaise,
            String failureReason,
            Instant expiresAt) {
        jdbcClient.sql("""
                INSERT INTO orders (
                    id, customer_id, idempotency_key, request_hash, status,
                    total_paise, failure_reason, expires_at
                ) VALUES (
                    :id, :customerId, :idempotencyKey, :requestHash, :status,
                    :totalPaise, :failureReason, :expiresAt
                )
                """)
            .param("id", id)
            .param("customerId", customerId)
            .param("idempotencyKey", idempotencyKey)
            .param("requestHash", requestHash)
            .param("status", status.name())
            .param("totalPaise", totalPaise)
            .param("failureReason", failureReason)
            .param("expiresAt", expiresAt != null ? Timestamp.from(expiresAt) : null)
            .update();
    }

    public void insertOrderItem(UUID orderId, String sku, int quantity, long unitPricePaise) {
        jdbcClient.sql("""
                INSERT INTO order_items (order_id, sku, quantity, unit_price_paise)
                VALUES (:orderId, :sku, :quantity, :unitPricePaise)
                """)
            .param("orderId", orderId)
            .param("sku", sku)
            .param("quantity", quantity)
            .param("unitPricePaise", unitPricePaise)
            .update();
    }

    public List<OrderItemRecord> findItemsByOrderId(UUID orderId) {
        return jdbcClient.sql("""
                SELECT sku, quantity, unit_price_paise
                FROM order_items
                WHERE order_id = :orderId
                ORDER BY sku ASC
                """)
            .param("orderId", orderId)
            .query((rs, rowNum) -> new OrderItemRecord(
                rs.getString("sku"),
                rs.getInt("quantity"),
                rs.getLong("unit_price_paise")
            ))
            .list();
    }

    public List<OrderReservationRecord> findReservationsByOrderId(UUID orderId) {
        return jdbcClient.sql("""
                SELECT order_id, sku, quantity, status, created_at, updated_at
                FROM order_reservations
                WHERE order_id = :orderId
                ORDER BY sku ASC
                """)
            .param("orderId", orderId)
            .query((rs, rowNum) -> new OrderReservationRecord(
                rs.getObject("order_id", UUID.class),
                rs.getString("sku"),
                rs.getInt("quantity"),
                rs.getString("status"),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant()
            ))
            .list();
    }

    public Optional<OrderDetailResponse.ShipmentSummary> findShipmentByOrderId(UUID orderId) {
        return jdbcClient.sql("""
                SELECT id, carrier, tracking_number, label_url, created_at
                FROM shipments
                WHERE order_id = :orderId
                """)
            .param("orderId", orderId)
            .query((rs, rowNum) -> new OrderDetailResponse.ShipmentSummary(
                rs.getObject("id", UUID.class),
                rs.getString("carrier"),
                rs.getString("tracking_number"),
                rs.getString("label_url"),
                rs.getTimestamp("created_at").toInstant()
            ))
            .optional();
    }

    public void setPaymentRef(UUID orderId, String paymentRef) {
        jdbcClient.sql("""
                UPDATE orders
                SET payment_ref = :paymentRef,
                    updated_at = NOW()
                WHERE id = :orderId
                """)
            .param("orderId", orderId)
            .param("paymentRef", paymentRef)
            .update();
    }

    /**
     * Claims up to {@code batchSize} expired active orders using {@code FOR UPDATE SKIP LOCKED}.
     */
    public List<OrderRecord> lockExpiredOrders(int batchSize) {
        return jdbcClient.sql("""
                SELECT id, customer_id, idempotency_key, request_hash, status, total_paise,
                       payment_ref, failure_reason, expires_at, created_at, updated_at
                FROM orders
                WHERE status IN ('STOCK_RESERVED', 'PAYMENT_PENDING')
                  AND expires_at IS NOT NULL
                  AND expires_at <= NOW()
                ORDER BY expires_at ASC
                LIMIT :batchSize
                FOR UPDATE SKIP LOCKED
                """)
            .param("batchSize", batchSize)
            .query(this::mapOrder)
            .list();
    }

    private OrderRecord mapOrder(ResultSet rs, int rowNum) throws SQLException {
        Timestamp expires = rs.getTimestamp("expires_at");
        return new OrderRecord(
            rs.getObject("id", UUID.class),
            rs.getString("customer_id"),
            rs.getString("idempotency_key"),
            rs.getString("request_hash"),
            OrderStatus.valueOf(rs.getString("status")),
            rs.getLong("total_paise"),
            rs.getString("payment_ref"),
            rs.getString("failure_reason"),
            expires != null ? expires.toInstant() : null,
            rs.getTimestamp("created_at").toInstant(),
            rs.getTimestamp("updated_at").toInstant()
        );
    }
}
