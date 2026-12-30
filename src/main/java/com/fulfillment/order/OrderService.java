package com.fulfillment.order;

import com.fulfillment.audit.OrderEventLogRepository;
import com.fulfillment.domain.HashingAndJson;
import com.fulfillment.domain.OrderStatus;
import com.fulfillment.domain.ResourceNotFoundException;
import com.fulfillment.domain.UnprocessableEntityException;
import com.fulfillment.inventory.InventoryItem;
import com.fulfillment.inventory.InventoryRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Handles order creation with strict idempotency, deadlock-free inventory
 * locking (sorted SKUs locked BEFORE {@code order_items} insert), and clean
 * commitment of out-of-stock orders as {@code FAILED}.
 */
@Service
public class OrderService {

    private final OrderRepository orderRepository;
    private final InventoryRepository inventoryRepository;
    private final OrderEventLogRepository eventLogRepository;
    private final TransactionTemplate tx;
    private final int reservationTtlMinutes;
    private final int lockTimeoutMs;
    private final String reservationStrategy;

    public OrderService(
            OrderRepository orderRepository,
            InventoryRepository inventoryRepository,
            OrderEventLogRepository eventLogRepository,
            TransactionTemplate tx,
            @Value("${app.order.reservation-ttl-minutes:15}") int reservationTtlMinutes,
            @Value("${app.order.lock-timeout-ms:2000}") int lockTimeoutMs,
            @Value("${app.order.reservation-strategy:pessimistic}") String reservationStrategy) {
        this.orderRepository = orderRepository;
        this.inventoryRepository = inventoryRepository;
        this.eventLogRepository = eventLogRepository;
        this.tx = tx;
        this.reservationTtlMinutes = reservationTtlMinutes;
        this.lockTimeoutMs = lockTimeoutMs;
        this.reservationStrategy = reservationStrategy;
    }

    public CreateOrderResult createOrder(String idempotencyKey, CreateOrderRequest request) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("Idempotency-Key header is required");
        }
        String trimmedKey = idempotencyKey.trim();
        String customerId = request.customerId().trim();

        // Aggregate duplicate SKUs and sort deterministically to guarantee global lock ordering.
        TreeMap<String, Integer> sortedLines = new TreeMap<>();
        for (CreateOrderRequest.OrderLineRequest line : request.items()) {
            sortedLines.merge(line.sku().trim(), line.quantity(), Math::addExact);
        }
        List<String> sortedSkus = List.copyOf(sortedLines.keySet());
        String requestHash = computeCanonicalHash(customerId, sortedLines);

        // Fast-path idempotency check before acquiring inventory locks.
        Optional<OrderRecord> existing = orderRepository.findByCustomerAndIdempotencyKey(customerId, trimmedKey);
        if (existing.isPresent()) {
            return handleReplay(existing.get(), requestHash);
        }

        try {
            return tx.execute(status -> createOrderInTransaction(
                customerId, trimmedKey, requestHash, sortedLines, sortedSkus
            ));
        } catch (DuplicateKeyException ex) {
            // Two concurrent requests raced on the same (customer_id, idempotency_key).
            OrderRecord winner = orderRepository.findByCustomerAndIdempotencyKey(customerId, trimmedKey)
                .orElseThrow(() -> ex);
            return handleReplay(winner, requestHash);
        }
    }

    private CreateOrderResult createOrderInTransaction(
            String customerId,
            String idempotencyKey,
            String requestHash,
            TreeMap<String, Integer> sortedLines,
            List<String> sortedSkus) {
        orderRepository.setLocalLockTimeout(lockTimeoutMs);

        // Re-check inside transaction after setting lock timeout.
        Optional<OrderRecord> existing = orderRepository.findByCustomerAndIdempotencyKey(customerId, idempotencyKey);
        if (existing.isPresent()) {
            return handleReplay(existing.get(), requestHash);
        }

        if ("conditional".equalsIgnoreCase(reservationStrategy)) {
            return createOrderWithConditionalUpdates(customerId, idempotencyKey, requestHash, sortedLines, sortedSkus);
        }
        return createOrderWithPessimisticLocks(customerId, idempotencyKey, requestHash, sortedLines, sortedSkus);
    }

    private CreateOrderResult createOrderWithPessimisticLocks(
            String customerId,
            String idempotencyKey,
            String requestHash,
            TreeMap<String, Integer> sortedLines,
            List<String> sortedSkus) {
        // 1. Lock inventory rows FIRST in sorted SKU order (before inserting order_items).
        Map<String, InventoryItem> locked = inventoryRepository.lockBySkusSorted(sortedSkus);

        // 2. Validate every SKU exists.
        List<String> missingSkus = sortedSkus.stream()
            .filter(sku -> !locked.containsKey(sku))
            .toList();
        if (!missingSkus.isEmpty()) {
            throw new UnprocessableEntityException("unknown-sku", "Unknown SKU(s): " + String.join(", ", missingSkus));
        }

        // 3. Check ALL lines before changing any stock row.
        long totalPaise = 0L;
        String insufficientSku = null;
        for (Map.Entry<String, Integer> line : sortedLines.entrySet()) {
            InventoryItem item = locked.get(line.getKey());
            int qty = line.getValue();
            totalPaise = Math.addExact(totalPaise, Math.multiplyExact(item.unitPricePaise(), qty));
            if (insufficientSku == null && item.available() < qty) {
                insufficientSku = item.sku();
            }
        }

        UUID orderId = UUID.randomUUID();
        if (insufficientSku != null) {
            return commitFailedOrder(
                orderId, customerId, idempotencyKey, requestHash, sortedLines, locked, totalPaise, insufficientSku
            );
        }

        // 4. All lines available: insert order (CREATED), then order_items (after inventory locks).
        Instant expiresAt = Instant.now().plus(Duration.ofMinutes(reservationTtlMinutes));
        orderRepository.insertOrder(
            orderId, customerId, idempotencyKey, requestHash, OrderStatus.STOCK_RESERVED, totalPaise, null, expiresAt
        );
        eventLogRepository.append(
            orderId, "ORDER_CREATED", null, OrderStatus.CREATED, customerId,
            HashingAndJson.jsonObject(Map.of("totalPaise", totalPaise, "strategy", "pessimistic"))
        );

        for (Map.Entry<String, Integer> line : sortedLines.entrySet()) {
            InventoryItem item = locked.get(line.getKey());
            int qty = line.getValue();
            orderRepository.insertOrderItem(orderId, item.sku(), qty, item.unitPricePaise());
            inventoryRepository.increaseReserved(item.sku(), qty);
            inventoryRepository.insertReservation(orderId, item.sku(), qty);
        }

        eventLogRepository.append(
            orderId, "STOCK_RESERVED", OrderStatus.CREATED, OrderStatus.STOCK_RESERVED, "SYSTEM",
            HashingAndJson.jsonObject(Map.of("expiresAt", expiresAt.toString(), "lineCount", sortedLines.size()))
        );

        return new CreateOrderResult(Outcome.CREATED, getOrderDetail(orderId));
    }

    /**
     * Alternative strategy for the Phase 7 k6 benchmark comparing conditional
     * {@code UPDATE ... WHERE on_hand - reserved >= qty} against {@code FOR UPDATE}.
     */
    private CreateOrderResult createOrderWithConditionalUpdates(
            String customerId,
            String idempotencyKey,
            String requestHash,
            TreeMap<String, Integer> sortedLines,
            List<String> sortedSkus) {
        Map<String, InventoryItem> catalog = inventoryRepository.findBySkus(sortedSkus);
        List<String> missingSkus = sortedSkus.stream()
            .filter(sku -> !catalog.containsKey(sku))
            .toList();
        if (!missingSkus.isEmpty()) {
            throw new UnprocessableEntityException("unknown-sku", "Unknown SKU(s): " + String.join(", ", missingSkus));
        }

        long totalPaise = 0L;
        List<Map.Entry<String, Integer>> applied = new ArrayList<>();
        String insufficientSku = null;

        for (Map.Entry<String, Integer> line : sortedLines.entrySet()) {
            InventoryItem item = catalog.get(line.getKey());
            int qty = line.getValue();
            totalPaise = Math.addExact(totalPaise, Math.multiplyExact(item.unitPricePaise(), qty));
            if (insufficientSku == null) {
                if (inventoryRepository.tryConditionalReserve(item.sku(), qty)) {
                    applied.add(line);
                } else {
                    insufficientSku = item.sku();
                }
            }
        }

        UUID orderId = UUID.randomUUID();
        if (insufficientSku != null) {
            // Compensate any earlier conditional increments inside this tx so we reserve nothing.
            for (Map.Entry<String, Integer> prev : applied) {
                inventoryRepository.releaseReserved(prev.getKey(), prev.getValue());
            }
            return commitFailedOrder(
                orderId, customerId, idempotencyKey, requestHash, sortedLines, catalog, totalPaise, insufficientSku
            );
        }

        Instant expiresAt = Instant.now().plus(Duration.ofMinutes(reservationTtlMinutes));
        orderRepository.insertOrder(
            orderId, customerId, idempotencyKey, requestHash, OrderStatus.STOCK_RESERVED, totalPaise, null, expiresAt
        );
        eventLogRepository.append(
            orderId, "ORDER_CREATED", null, OrderStatus.CREATED, customerId,
            HashingAndJson.jsonObject(Map.of("totalPaise", totalPaise, "strategy", "conditional"))
        );

        for (Map.Entry<String, Integer> line : sortedLines.entrySet()) {
            InventoryItem item = catalog.get(line.getKey());
            int qty = line.getValue();
            orderRepository.insertOrderItem(orderId, item.sku(), qty, item.unitPricePaise());
            inventoryRepository.insertReservation(orderId, item.sku(), qty);
        }

        eventLogRepository.append(
            orderId, "STOCK_RESERVED", OrderStatus.CREATED, OrderStatus.STOCK_RESERVED, "SYSTEM",
            HashingAndJson.jsonObject(Map.of("expiresAt", expiresAt.toString(), "lineCount", sortedLines.size()))
        );

        return new CreateOrderResult(Outcome.CREATED, getOrderDetail(orderId));
    }

    private CreateOrderResult commitFailedOrder(
            UUID orderId,
            String customerId,
            String idempotencyKey,
            String requestHash,
            TreeMap<String, Integer> sortedLines,
            Map<String, InventoryItem> items,
            long totalPaise,
            String insufficientSku) {
        String reason = "Insufficient stock for SKU " + insufficientSku;
        orderRepository.insertOrder(
            orderId, customerId, idempotencyKey, requestHash, OrderStatus.FAILED, totalPaise, reason, null
        );
        for (Map.Entry<String, Integer> line : sortedLines.entrySet()) {
            InventoryItem item = items.get(line.getKey());
            orderRepository.insertOrderItem(orderId, item.sku(), line.getValue(), item.unitPricePaise());
        }
        eventLogRepository.append(
            orderId, "ORDER_CREATED", null, OrderStatus.CREATED, customerId,
            HashingAndJson.jsonObject(Map.of("totalPaise", totalPaise))
        );
        eventLogRepository.append(
            orderId, "ORDER_FAILED_OUT_OF_STOCK", OrderStatus.CREATED, OrderStatus.FAILED, "SYSTEM",
            HashingAndJson.jsonObject(Map.of("sku", insufficientSku, "reason", reason))
        );
        return new CreateOrderResult(Outcome.OUT_OF_STOCK, getOrderDetail(orderId));
    }

    private CreateOrderResult handleReplay(OrderRecord existing, String requestHash) {
        if (!existing.requestHash().equals(requestHash)) {
            throw new UnprocessableEntityException(
                "idempotency-key-reused",
                "Idempotency-Key was already used with a different request payload"
            );
        }
        OrderDetailResponse detail = getOrderDetail(existing.id());
        if (existing.status() == OrderStatus.FAILED) {
            return new CreateOrderResult(Outcome.OUT_OF_STOCK, detail);
        }
        return new CreateOrderResult(Outcome.REPLAY, detail);
    }

    public List<OrderRecord> listOrders(OrderStatus statusFilter, int limit, int offset) {
        int safeLimit = Math.min(Math.max(limit, 1), 100);
        int safeOffset = Math.max(offset, 0);
        return orderRepository.findAll(statusFilter, safeLimit, safeOffset);
    }

    public OrderDetailResponse getOrderDetail(UUID orderId) {
        OrderRecord order = orderRepository.findById(orderId)
            .orElseThrow(() -> new ResourceNotFoundException("Order not found: " + orderId));
        return new OrderDetailResponse(
            order.id(),
            order.customerId(),
            OrderSummaryResponse.maskSecret(order.idempotencyKey()),
            order.status(),
            order.totalPaise(),
            order.paymentRef(),
            order.failureReason(),
            order.expiresAt(),
            order.createdAt(),
            order.updatedAt(),
            orderRepository.findItemsByOrderId(orderId),
            orderRepository.findReservationsByOrderId(orderId),
            orderRepository.findShipmentByOrderId(orderId).orElse(null)
        );
    }

    private String computeCanonicalHash(String customerId, TreeMap<String, Integer> sortedLines) {
        StringBuilder canonical = new StringBuilder(customerId).append('|');
        for (Map.Entry<String, Integer> entry : sortedLines.entrySet()) {
            canonical.append(entry.getKey()).append('=').append(entry.getValue()).append(';');
        }
        return HashingAndJson.sha256Hex(canonical.toString());
    }

    public enum Outcome {
        CREATED,
        REPLAY,
        OUT_OF_STOCK
    }

    public record CreateOrderResult(Outcome outcome, OrderDetailResponse order) {}
}
