package com.fulfillment.inventory;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Plain-SQL repository for {@code inventory} and {@code order_reservations}.
 * Callers must lock SKUs in sorted order before inserting {@code order_items}
 * or mutating stock counters.
 */
@Repository
public class InventoryRepository {

    private final JdbcClient jdbcClient;

    public InventoryRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public List<InventoryItem> findAll() {
        return jdbcClient.sql("""
                SELECT sku, name, unit_price_paise, on_hand, reserved, updated_at
                FROM inventory
                ORDER BY sku ASC
                """)
            .query((rs, rowNum) -> new InventoryItem(
                rs.getString("sku"),
                rs.getString("name"),
                rs.getLong("unit_price_paise"),
                rs.getInt("on_hand"),
                rs.getInt("reserved"),
                rs.getTimestamp("updated_at").toInstant()
            ))
            .list();
    }

    /**
     * Locks requested SKUs in ascending SKU order using {@code SELECT ... FOR UPDATE}.
     */
    public Map<String, InventoryItem> lockBySkusSorted(List<String> sortedSkus) {
        List<InventoryItem> rows = jdbcClient.sql("""
                SELECT sku, name, unit_price_paise, on_hand, reserved, updated_at
                FROM inventory
                WHERE sku IN (:skus)
                ORDER BY sku ASC
                FOR UPDATE
                """)
            .param("skus", sortedSkus)
            .query((rs, rowNum) -> new InventoryItem(
                rs.getString("sku"),
                rs.getString("name"),
                rs.getLong("unit_price_paise"),
                rs.getInt("on_hand"),
                rs.getInt("reserved"),
                rs.getTimestamp("updated_at").toInstant()
            ))
            .list();

        return rows.stream().collect(Collectors.toMap(InventoryItem::sku, item -> item));
    }

    public Map<String, InventoryItem> findBySkus(List<String> skus) {
        List<InventoryItem> rows = jdbcClient.sql("""
                SELECT sku, name, unit_price_paise, on_hand, reserved, updated_at
                FROM inventory
                WHERE sku IN (:skus)
                ORDER BY sku ASC
                """)
            .param("skus", skus)
            .query((rs, rowNum) -> new InventoryItem(
                rs.getString("sku"),
                rs.getString("name"),
                rs.getLong("unit_price_paise"),
                rs.getInt("on_hand"),
                rs.getInt("reserved"),
                rs.getTimestamp("updated_at").toInstant()
            ))
            .list();

        return rows.stream().collect(Collectors.toMap(InventoryItem::sku, item -> item));
    }

    public void increaseReserved(String sku, int quantity) {
        int updated = jdbcClient.sql("""
                UPDATE inventory
                SET reserved = reserved + :qty,
                    updated_at = NOW()
                WHERE sku = :sku
                  AND reserved + :qty <= on_hand
                """)
            .param("sku", sku)
            .param("qty", quantity)
            .update();
        if (updated != 1) {
            throw new IllegalStateException("Failed to reserve " + quantity + " of SKU " + sku);
        }
    }

    /**
     * Conditional atomic reservation used when comparing {@code conditional}
     * updates against {@code FOR UPDATE} locking in Phase 7 benchmarks.
     */
    public boolean tryConditionalReserve(String sku, int quantity) {
        int updated = jdbcClient.sql("""
                UPDATE inventory
                SET reserved = reserved + :qty,
                    updated_at = NOW()
                WHERE sku = :sku
                  AND (on_hand - reserved) >= :qty
                """)
            .param("sku", sku)
            .param("qty", quantity)
            .update();
        return updated == 1;
    }

    public void releaseReserved(String sku, int quantity) {
        int updated = jdbcClient.sql("""
                UPDATE inventory
                SET reserved = reserved - :qty,
                    updated_at = NOW()
                WHERE sku = :sku
                  AND reserved >= :qty
                """)
            .param("sku", sku)
            .param("qty", quantity)
            .update();
        if (updated != 1) {
            throw new IllegalStateException("Failed to release " + quantity + " of SKU " + sku);
        }
    }

    public void consumeReserved(String sku, int quantity) {
        int updated = jdbcClient.sql("""
                UPDATE inventory
                SET on_hand = on_hand - :qty,
                    reserved = reserved - :qty,
                    updated_at = NOW()
                WHERE sku = :sku
                  AND reserved >= :qty
                  AND on_hand >= :qty
                """)
            .param("sku", sku)
            .param("qty", quantity)
            .update();
        if (updated != 1) {
            throw new IllegalStateException("Failed to consume " + quantity + " of SKU " + sku);
        }
    }

    public void insertReservation(UUID orderId, String sku, int quantity) {
        jdbcClient.sql("""
                INSERT INTO order_reservations (order_id, sku, quantity, status)
                VALUES (:orderId, :sku, :qty, 'ACTIVE')
                """)
            .param("orderId", orderId)
            .param("sku", sku)
            .param("qty", quantity)
            .update();
    }

    public void updateReservationStatus(UUID orderId, String fromStatus, String toStatus) {
        jdbcClient.sql("""
                UPDATE order_reservations
                SET status = :toStatus,
                    updated_at = NOW()
                WHERE order_id = :orderId
                  AND status = :fromStatus
                """)
            .param("orderId", orderId)
            .param("fromStatus", fromStatus)
            .param("toStatus", toStatus)
            .update();
    }

    public void restock(String sku, int addOnHand) {
        jdbcClient.sql("""
                UPDATE inventory
                SET on_hand = on_hand + :qty,
                    updated_at = NOW()
                WHERE sku = :sku
                """)
            .param("sku", sku)
            .param("qty", addOnHand)
            .update();
    }
}
