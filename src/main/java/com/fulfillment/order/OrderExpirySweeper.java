package com.fulfillment.order;

import com.fulfillment.domain.OrderStatus;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Authoritative PostgreSQL-backed expiry sweeper. Finds expired reservations
 * with {@code FOR UPDATE SKIP LOCKED}, releases stock, and cancels orders.
 * Does NOT rely on Redis key-expiry notifications.
 */
@Component
public class OrderExpirySweeper {

    private static final Logger log = LoggerFactory.getLogger(OrderExpirySweeper.class);

    private final OrderRepository orderRepository;
    private final OrderLifecycleService lifecycleService;
    private final TransactionTemplate tx;
    private final int batchSize;
    private final int lockTimeoutMs;

    public OrderExpirySweeper(
            OrderRepository orderRepository,
            OrderLifecycleService lifecycleService,
            TransactionTemplate tx,
            @Value("${app.order.expiry-batch-size:25}") int batchSize,
            @Value("${app.order.lock-timeout-ms:2000}") int lockTimeoutMs) {
        this.orderRepository = orderRepository;
        this.lifecycleService = lifecycleService;
        this.tx = tx;
        this.batchSize = batchSize;
        this.lockTimeoutMs = lockTimeoutMs;
    }

    @Scheduled(fixedDelayString = "${app.order.expiry-sweep-ms:30000}")
    public int sweepExpiredOrders() {
        Integer count = tx.execute(status -> {
            orderRepository.setLocalLockTimeout(lockTimeoutMs);
            List<OrderRecord> expired = orderRepository.lockExpiredOrders(batchSize);
            int cancelled = 0;
            for (OrderRecord order : expired) {
                lifecycleService.releaseActiveReservationsAndTransition(
                    order,
                    OrderStatus.CANCELLED,
                    "ORDER_EXPIRED",
                    "EXPIRY_SWEEPER",
                    "RESERVATION_EXPIRED"
                );
                cancelled++;
            }
            return cancelled;
        });
        int result = count != null ? count : 0;
        if (result > 0) {
            log.info("Expired and released {} order reservation(s)", result);
        }
        return result;
    }
}
