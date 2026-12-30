package com.fulfillment.payment;

public record PaymentWebhookPayload(
    String provider,
    String eventId,
    String eventType,
    String paymentRef,
    long amountPaise,
    String currency
) {}
