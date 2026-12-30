package com.fulfillment.worker;

import java.time.Instant;
import java.util.UUID;

public record JobRecord(
    UUID id,
    UUID orderId,
    JobType jobType,
    JobStatus status,
    int attempts,
    Instant nextRunAt,
    Instant leaseUntil,
    String lastError,
    Instant createdAt,
    Instant updatedAt
) {
    public enum JobType {
        CREATE_SHIPPING_LABEL,
        SEND_NOTIFICATION,
        REFUND_PAYMENT
    }

    public enum JobStatus {
        PENDING,
        RUNNING,
        SUCCEEDED,
        DEAD
    }
}
