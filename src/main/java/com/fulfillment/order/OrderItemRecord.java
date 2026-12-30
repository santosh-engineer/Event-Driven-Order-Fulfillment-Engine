package com.fulfillment.order;

public record OrderItemRecord(
    String sku,
    int quantity,
    long unitPricePaise
) {}
