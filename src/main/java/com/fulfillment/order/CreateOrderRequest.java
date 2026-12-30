package com.fulfillment.order;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import java.util.List;

public record CreateOrderRequest(
    @NotBlank(message = "customerId is required")
    String customerId,
    @NotEmpty(message = "items must not be empty")
    List<@Valid OrderLineRequest> items
) {
    public record OrderLineRequest(
        @NotBlank(message = "sku is required")
        String sku,
        @Min(value = 1, message = "quantity must be at least 1")
        int quantity
    ) {}
}
