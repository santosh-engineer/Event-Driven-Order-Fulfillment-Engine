package com.fulfillment.order;

import com.fulfillment.domain.OrderStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderDetailResponse(
    UUID id,
    String customerId,
    String idempotencyKeyMasked,
    OrderStatus status,
    long totalPaise,
    String paymentRef,
    String failureReason,
    Instant expiresAt,
    Instant createdAt,
    Instant updatedAt,
    List<OrderItemRecord> items,
    List<OrderReservationRecord> reservations,
    ShipmentSummary shipment
) {
    public record ShipmentSummary(
        UUID id,
        String carrier,
        String trackingNumber,
        String labelUrl,
        Instant createdAt
    ) {}
}
