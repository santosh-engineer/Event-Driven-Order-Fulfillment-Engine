package com.fulfillment.order;

import com.fulfillment.domain.OrderStatus;
import java.time.Instant;
import java.util.UUID;

public record OrderRecord(
    UUID id,
    String customerId,
    String idempotencyKey,
    String requestHash,
    OrderStatus status,
    long totalPaise,
    String paymentRef,
    String failureReason,
    Instant expiresAt,
    Instant createdAt,
    Instant updatedAt
) {}
