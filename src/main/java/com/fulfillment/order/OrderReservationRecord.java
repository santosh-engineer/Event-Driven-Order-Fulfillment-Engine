package com.fulfillment.order;

import java.time.Instant;
import java.util.UUID;

public record OrderReservationRecord(
    UUID orderId,
    String sku,
    int quantity,
    String status,
    Instant createdAt,
    Instant updatedAt
) {}
