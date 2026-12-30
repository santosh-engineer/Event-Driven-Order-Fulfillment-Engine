package com.fulfillment.inventory;

import java.time.Instant;

public record InventoryItem(
    String sku,
    String name,
    long unitPricePaise,
    int onHand,
    int reserved,
    Instant updatedAt
) {
    public int available() {
        return onHand - reserved;
    }
}
