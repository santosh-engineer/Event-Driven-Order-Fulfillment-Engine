package com.fulfillment.domain;

import com.fulfillment.audit.OrderEventLogRepository;
import java.util.UUID;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

/**
 * Executes every order status change as a compare-and-set UPDATE
 * ({@code WHERE id = ? AND status = ?}) and writes an append-only event log
 * entry inside the caller's active database transaction.
 */
@Component
public class OrderStateTransitioner {

    private final JdbcClient jdbcClient;
    private final OrderEventLogRepository eventLogRepository;

    public OrderStateTransitioner(JdbcClient jdbcClient, OrderEventLogRepository eventLogRepository) {
        this.jdbcClient = jdbcClient;
        this.eventLogRepository = eventLogRepository;
    }

    /**
     * Attempts a compare-and-set transition. Returns {@code true} if the row
     * matched {@code expectedFrom} and was updated, or {@code false} otherwise.
     */
    public boolean transitionIfCurrent(
            UUID orderId,
            OrderStatus expectedFrom,
            OrderStatus targetTo,
            String eventType,
            String actor,
            String detailsJson,
            String failureReason) {
        expectedFrom.requireTransitionTo(targetTo);

        int updated = jdbcClient.sql("""
                UPDATE orders
                SET status = :toStatus,
                    failure_reason = COALESCE(:failureReason, failure_reason),
                    updated_at = NOW()
                WHERE id = :orderId
                  AND status = :fromStatus
                """)
            .param("orderId", orderId)
            .param("fromStatus", expectedFrom.name())
            .param("toStatus", targetTo.name())
            .param("failureReason", failureReason)
            .update();

        if (updated == 0) {
            return false;
        }

        eventLogRepository.append(orderId, eventType, expectedFrom, targetTo, actor, detailsJson);
        return true;
    }

    /**
     * Performs a compare-and-set transition and throws
     * {@link InvalidStateTransitionException} if the row was no longer in
     * {@code expectedFrom}.
     */
    public void transitionOrThrow(
            UUID orderId,
            OrderStatus expectedFrom,
            OrderStatus targetTo,
            String eventType,
            String actor,
            String detailsJson,
            String failureReason) {
        boolean transitioned = transitionIfCurrent(
            orderId, expectedFrom, targetTo, eventType, actor, detailsJson, failureReason
        );
        if (!transitioned) {
            throw new InvalidStateTransitionException(
                "Order " + orderId + " could not transition from " + expectedFrom + " to " + targetTo
                    + " because its current status changed"
            );
        }
    }
}
