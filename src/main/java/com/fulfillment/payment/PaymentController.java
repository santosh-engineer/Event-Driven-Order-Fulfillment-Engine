package com.fulfillment.payment;

import com.fulfillment.order.OrderLifecycleService;
import com.fulfillment.order.OrderRecord;
import java.util.UUID;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/orders")
public class PaymentController {

    private final OrderLifecycleService lifecycleService;

    public PaymentController(OrderLifecycleService lifecycleService) {
        this.lifecycleService = lifecycleService;
    }

    @PostMapping("/{id}/payment")
    public OrderLifecycleService.StartPaymentResponse startPayment(@PathVariable UUID id) {
        return lifecycleService.startPayment(id);
    }

    @PostMapping("/{id}/cancel")
    public OrderRecord cancelOrder(@PathVariable UUID id) {
        return lifecycleService.cancelOrder(id, "CUSTOMER", "Cancelled via API");
    }
}
