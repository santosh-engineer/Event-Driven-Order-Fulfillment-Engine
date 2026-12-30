package com.fulfillment.order;

import com.fulfillment.domain.ConflictException;
import com.fulfillment.domain.HashingAndJson;
import com.fulfillment.domain.OrderStateTransitioner;
import com.fulfillment.domain.OrderStatus;
import com.fulfillment.domain.ResourceNotFoundException;
import com.fulfillment.inventory.InventoryRepository;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Handles mutations on existing orders: starting payment, cancelling, and
 * releasing reserved inventory on failure/expiry. Always locks the order row
 * FIRST, then locks inventory rows in sorted SKU order.
 */
@Service
public class OrderLifecycleService {

    private final OrderRepository orderRepository;
    private final InventoryRepository inventoryRepository;
    private final OrderStateTransitioner stateTransitioner;
    private final TransactionTemplate tx;
    private final int lockTimeoutMs;

    public OrderLifecycleService(
            OrderRepository orderRepository,
            InventoryRepository inventoryRepository,
            OrderStateTransitioner stateTransitioner,
            TransactionTemplate tx,
            @Value("${app.order.lock-timeout-ms:2000}") int lockTimeoutMs) {
        this.orderRepository = orderRepository;
        this.inventoryRepository = inventoryRepository;
        this.stateTransitioner = stateTransitioner;
        this.tx = tx;
        this.lockTimeoutMs = lockTimeoutMs;
    }

    public StartPaymentResponse startPayment(UUID orderId) {
        return tx.execute(status -> {
            orderRepository.setLocalLockTimeout(lockTimeoutMs);
            OrderRecord order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));

            if (order.status() == OrderStatus.PAYMENT_PENDING && order.paymentRef() != null) {
                return new StartPaymentResponse(order.id(), order.status(), order.paymentRef(), order.totalPaise());
            }
            if (order.status() != OrderStatus.STOCK_RESERVED) {
                throw new ConflictException(
                    "Cannot start payment for order " + orderId + " in status " + order.status()
                );
            }

            String paymentRef = "pay_" + UUID.randomUUID().toString().replace("-", "");
            orderRepository.setPaymentRef(orderId, paymentRef);
            stateTransitioner.transitionOrThrow(
                orderId,
                OrderStatus.STOCK_RESERVED,
                OrderStatus.PAYMENT_PENDING,
                "PAYMENT_STARTED",
                "SYSTEM",
                HashingAndJson.jsonObject(Map.of("paymentRef", paymentRef, "totalPaise", order.totalPaise())),
                null
            );
            return new StartPaymentResponse(orderId, OrderStatus.PAYMENT_PENDING, paymentRef, order.totalPaise());
        });
    }

    public OrderRecord cancelOrder(UUID orderId, String actor, String reason) {
        return tx.execute(status -> {
            orderRepository.setLocalLockTimeout(lockTimeoutMs);
            OrderRecord order = orderRepository.lockById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));

            if (!order.status().canTransitionTo(OrderStatus.CANCELLED)) {
                throw new ConflictException(
                    "Cannot cancel order " + orderId + " in status " + order.status()
                );
            }

            releaseActiveReservationsAndTransition(
                order,
                OrderStatus.CANCELLED,
                "ORDER_CANCELLED",
                actor,
                reason
            );
            return orderRepository.findById(orderId).orElseThrow();
        });
    }

    /**
     * Releases all {@code ACTIVE} reservations for an already-locked order by
     * locking inventory rows in sorted SKU order, then transitions the order.
     */
    public void releaseActiveReservationsAndTransition(
            OrderRecord lockedOrder,
            OrderStatus targetStatus,
            String eventType,
            String actor,
            String reason) {
        List<OrderReservationRecord> active = orderRepository.findReservationsByOrderId(lockedOrder.id())
            .stream()
            .filter(r -> "ACTIVE".equals(r.status()))
            .toList();

        if (!active.isEmpty()) {
            List<String> sortedSkus = active.stream().map(OrderReservationRecord::sku).sorted().toList();
            inventoryRepository.lockBySkusSorted(sortedSkus);
            for (OrderReservationRecord res : active) {
                inventoryRepository.releaseReserved(res.sku(), res.quantity());
            }
            inventoryRepository.updateReservationStatus(lockedOrder.id(), "ACTIVE", "RELEASED");
        }

        stateTransitioner.transitionOrThrow(
            lockedOrder.id(),
            lockedOrder.status(),
            targetStatus,
            eventType,
            actor,
            HashingAndJson.jsonObject(Map.of(
                "reason", reason != null ? reason : "",
                "releasedLines", active.size()
            )),
            reason
        );
    }

    public record StartPaymentResponse(
        UUID orderId,
        OrderStatus status,
        String paymentRef,
        long totalPaise
    ) {}
}
