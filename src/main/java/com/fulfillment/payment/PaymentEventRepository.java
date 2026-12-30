package com.fulfillment.payment;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

@Repository
public class PaymentEventRepository {

    private final JdbcClient jdbcClient;

    public PaymentEventRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    public boolean tryInsert(
            String provider,
            String eventId,
            UUID orderId,
            String eventType,
            String rawPayloadJson,
            String payloadHash,
            String outcome) {
        int inserted = jdbcClient.sql("""
                INSERT INTO payment_events (
                    provider, event_id, order_id, event_type, payload, payload_hash, outcome
                ) VALUES (
                    :provider, :eventId, :orderId, :eventType, CAST(:payload AS jsonb), :payloadHash, :outcome
                )
                ON CONFLICT (provider, event_id) DO NOTHING
                """)
            .param("provider", provider)
            .param("eventId", eventId)
            .param("orderId", orderId)
            .param("eventType", eventType)
            .param("payload", rawPayloadJson)
            .param("payloadHash", payloadHash)
            .param("outcome", outcome)
            .update();
        return inserted == 1;
    }

    public Optional<PaymentEventRecord> find(String provider, String eventId) {
        return jdbcClient.sql("""
                SELECT provider, event_id, order_id, event_type, payload_hash, outcome
                FROM payment_events
                WHERE provider = :provider
                  AND event_id = :eventId
                """)
            .param("provider", provider)
            .param("eventId", eventId)
            .query((rs, rowNum) -> new PaymentEventRecord(
                rs.getString("provider"),
                rs.getString("event_id"),
                rs.getObject("order_id", UUID.class),
                rs.getString("event_type"),
                rs.getString("payload_hash"),
                rs.getString("outcome")
            ))
            .optional();
    }

    public void updateOutcome(String provider, String eventId, String outcome) {
        jdbcClient.sql("""
                UPDATE payment_events
                SET outcome = :outcome
                WHERE provider = :provider
                  AND event_id = :eventId
                """)
            .param("provider", provider)
            .param("eventId", eventId)
            .param("outcome", outcome)
            .update();
    }

    public record PaymentEventRecord(
        String provider,
        String eventId,
        UUID orderId,
        String eventType,
        String payloadHash,
        String outcome
    ) {}
}
