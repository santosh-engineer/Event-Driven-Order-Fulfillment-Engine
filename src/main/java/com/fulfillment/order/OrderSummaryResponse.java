package com.fulfillment.order;

import com.fulfillment.domain.OrderStatus;
import java.time.Instant;
import java.util.UUID;

/**
 * Public-safe order summary returned by {@code GET /api/v1/orders}.
 * Omits internal fields such as {@code requestHash}, {@code idempotencyKey},
 * and full {@code paymentRef}.
 */
public record OrderSummaryResponse(
    UUID id,
    String customerId,
    OrderStatus status,
    long totalPaise,
    String paymentRefMasked,
    String failureReason,
    Instant expiresAt,
    Instant createdAt,
    Instant updatedAt
) {
    public static OrderSummaryResponse from(OrderRecord r) {
        return new OrderSummaryResponse(
            r.id(),
            r.customerId(),
            r.status(),
            r.totalPaise(),
            maskSecret(r.paymentRef()),
            r.failureReason(),
            r.expiresAt(),
            r.createdAt(),
            r.updatedAt()
        );
    }

    public static String maskSecret(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.length() <= 6) {
            return "****";
        }
        return "****" + value.substring(value.length() - 6);
    }
}
