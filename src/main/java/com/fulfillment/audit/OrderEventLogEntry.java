package com.fulfillment.audit;

import com.fulfillment.domain.OrderStatus;
import java.time.Instant;
import java.util.UUID;

public record OrderEventLogEntry(
    long id,
    UUID orderId,
    String eventType,
    OrderStatus fromStatus,
    OrderStatus toStatus,
    String actor,
    String detailsJson,
    Instant createdAt
) {}
