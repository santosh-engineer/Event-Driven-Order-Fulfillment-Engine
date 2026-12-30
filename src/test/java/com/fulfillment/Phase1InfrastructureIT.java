package com.fulfillment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

class Phase1InfrastructureIT extends IntegrationTestBase {

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private RedisConnectionFactory redisConnectionFactory;

    @Test
    void flywayMigratesAllRequiredTablesAndSeedsInventory() {
        List<String> tables = jdbcClient.sql("""
                SELECT table_name
                FROM information_schema.tables
                WHERE table_schema = 'public'
                """)
            .query(String.class)
            .list();

        Set<String> expectedTables = Set.of(
            "inventory",
            "orders",
            "order_items",
            "order_reservations",
            "payment_events",
            "shipments",
            "jobs",
            "outbox_events",
            "order_event_logs"
        );
        assertTrue(tables.containsAll(expectedTables), "Missing tables; found: " + tables);

        long skuCount = jdbcClient.sql("SELECT COUNT(*) FROM inventory")
            .query(Long.class)
            .single();
        assertTrue(skuCount >= 1, "Expected seeded inventory SKUs");
    }

    @Test
    void redisRespondsToPing() {
        try (var connection = redisConnectionFactory.getConnection()) {
            assertEquals("PONG", connection.ping());
        }
    }
}
