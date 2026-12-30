package com.fulfillment.worker;

import com.fulfillment.domain.HashingAndJson;
import com.fulfillment.domain.OrderStateTransitioner;
import com.fulfillment.domain.OrderStatus;
import com.fulfillment.inventory.InventoryRepository;
import com.fulfillment.order.OrderRecord;
import com.fulfillment.order.OrderRepository;
import com.fulfillment.order.OrderReservationRecord;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Executes a claimed job with strict separation between DB transactions and
 * fake external calls (timeout shorter than the worker lease). Results are
 * committed only if {@code attempts} still matches the claim.
 */
@Service
public class JobExecutor {

    private static final Logger log = LoggerFactory.getLogger(JobExecutor.class);

    private final JobRepository jobRepository;
    private final OrderRepository orderRepository;
    private final InventoryRepository inventoryRepository;
    private final OrderStateTransitioner stateTransitioner;
    private final FakeCarrierClient carrierClient;
    private final FakeNotificationClient notificationClient;
    private final JdbcClient jdbcClient;
    private final TransactionTemplate tx;
    private final int maxAttempts;
    private final int leaseSeconds;
    private final int callTimeoutSeconds;
    private final int lockTimeoutMs;

    public JobExecutor(
            JobRepository jobRepository,
            OrderRepository orderRepository,
            InventoryRepository inventoryRepository,
            OrderStateTransitioner stateTransitioner,
            FakeCarrierClient carrierClient,
            FakeNotificationClient notificationClient,
            JdbcClient jdbcClient,
            TransactionTemplate tx,
            @Value("${app.worker.max-attempts:5}") int maxAttempts,
            @Value("${app.worker.lease-seconds:30}") int leaseSeconds,
            @Value("${app.worker.call-timeout-seconds:10}") int callTimeoutSeconds,
            @Value("${app.order.lock-timeout-ms:2000}") int lockTimeoutMs) {
        if (callTimeoutSeconds >= leaseSeconds) {
            throw new IllegalArgumentException("call-timeout-seconds must be strictly less than lease-seconds");
        }
        this.jobRepository = jobRepository;
        this.orderRepository = orderRepository;
        this.inventoryRepository = inventoryRepository;
        this.stateTransitioner = stateTransitioner;
        this.carrierClient = carrierClient;
        this.notificationClient = notificationClient;
        this.jdbcClient = jdbcClient;
        this.tx = tx;
        this.maxAttempts = maxAttempts;
        this.leaseSeconds = leaseSeconds;
        this.callTimeoutSeconds = callTimeoutSeconds;
        this.lockTimeoutMs = lockTimeoutMs;
    }

    /**
     * Attempts to claim a due job and execute it. Safe under duplicate delivery.
     *
     * @return {@code true} if the job was claimed and processed, {@code false} if skipped.
     */
    public boolean tryClaimAndExecute(UUID jobId) {
        Optional<JobRecord> claimedOpt = tx.execute(status ->
            jobRepository.claimForExecution(jobId, Instant.now().plus(Duration.ofSeconds(leaseSeconds)))
        );
        if (claimedOpt == null || claimedOpt.isEmpty()) {
            return false;
        }
        JobRecord claimed = claimedOpt.get();
        executeClaimedJob(claimed);
        return true;
    }

    /**
     * Executes an already-claimed job outside any open DB transaction.
     */
    public void executeClaimedJob(JobRecord claimed) {
        try {
            switch (claimed.jobType()) {
                case CREATE_SHIPPING_LABEL -> {
                    FakeCarrierClient.ShippingLabel label = callWithTimeout(() ->
                        carrierClient.createLabel(claimed.id().toString(), claimed.orderId().toString())
                    );
                    saveShipmentAndComplete(claimed, label);
                }
                case SEND_NOTIFICATION -> {
                    callWithTimeout(() -> {
                        notificationClient.sendOrderPaidNotification(
                            claimed.id().toString(), claimed.orderId().toString()
                        );
                        return null;
                    });
                    tx.executeWithoutResult(status ->
                        jobRepository.markSucceededIfAttemptMatches(claimed.id(), claimed.attempts())
                    );
                }
                case REFUND_PAYMENT -> {
                    callWithTimeout(() -> {
                        notificationClient.sendRefundRequest(
                            claimed.id().toString(), claimed.orderId().toString()
                        );
                        return null;
                    });
                    tx.executeWithoutResult(status ->
                        jobRepository.markSucceededIfAttemptMatches(claimed.id(), claimed.attempts())
                    );
                }
            }
        } catch (Exception ex) {
            String message = ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
            Instant nextRun = RetryBackoff.nextRunAt(claimed.attempts(), Instant.now());
            log.warn("Job {} ({}) attempt {}/{} failed: {}",
                claimed.id(), claimed.jobType(), claimed.attempts(), maxAttempts, message);
            tx.executeWithoutResult(status ->
                jobRepository.markRetryOrDeadIfAttemptMatches(
                    claimed.id(), claimed.attempts(), maxAttempts, nextRun, message
                )
            );
        }
    }

    private void saveShipmentAndComplete(JobRecord claimed, FakeCarrierClient.ShippingLabel label) {
        tx.executeWithoutResult(status -> {
            orderRepository.setLocalLockTimeout(lockTimeoutMs);

            // Guard result write against stale attempt ownership after lease recovery.
            boolean won = jobRepository.markSucceededIfAttemptMatches(claimed.id(), claimed.attempts());
            if (!won) {
                log.warn("Discarding stale result for job {} attempt {}", claimed.id(), claimed.attempts());
                return;
            }

            // Lock order row FIRST.
            OrderRecord order = orderRepository.lockById(claimed.orderId()).orElseThrow();

            // Idempotent shipment insert (UNIQUE order_id).
            jdbcClient.sql("""
                    INSERT INTO shipments (id, order_id, carrier, tracking_number, label_url)
                    VALUES (:id, :orderId, :carrier, :trackingNumber, :labelUrl)
                    ON CONFLICT (order_id) DO NOTHING
                    """)
                .param("id", UUID.randomUUID())
                .param("orderId", order.id())
                .param("carrier", label.carrier())
                .param("trackingNumber", label.trackingNumber())
                .param("labelUrl", label.labelUrl())
                .update();

            if (order.status() == OrderStatus.PAID) {
                List<OrderReservationRecord> confirmed = orderRepository.findReservationsByOrderId(order.id())
                    .stream()
                    .filter(r -> "CONFIRMED".equals(r.status()))
                    .toList();
                if (!confirmed.isEmpty()) {
                    List<String> sortedSkus = confirmed.stream().map(OrderReservationRecord::sku).sorted().toList();
                    inventoryRepository.lockBySkusSorted(sortedSkus);
                    for (OrderReservationRecord res : confirmed) {
                        inventoryRepository.consumeReserved(res.sku(), res.quantity());
                    }
                    inventoryRepository.updateReservationStatus(order.id(), "CONFIRMED", "CONSUMED");
                }
                stateTransitioner.transitionOrThrow(
                    order.id(),
                    OrderStatus.PAID,
                    OrderStatus.SHIPPED,
                    "ORDER_SHIPPED",
                    "WORKER",
                    HashingAndJson.jsonObject(Map.of(
                        "carrier", label.carrier(),
                        "trackingNumber", label.trackingNumber(),
                        "jobId", claimed.id().toString()
                    )),
                    null
                );
            }
        });
    }

    private <T> T callWithTimeout(java.util.concurrent.Callable<T> callable) throws Exception {
        CompletableFuture<T> future = CompletableFuture.supplyAsync(() -> {
            try {
                return callable.call();
            } catch (RuntimeException re) {
                throw re;
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        try {
            return future.get(callTimeoutSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            throw new IllegalStateException("External call timed out after " + callTimeoutSeconds + "s", te);
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof Exception e) {
                throw e;
            }
            throw new RuntimeException(cause);
        }
    }
}
