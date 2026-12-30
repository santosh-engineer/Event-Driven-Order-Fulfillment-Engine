package com.fulfillment.worker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fulfillment.IntegrationTestBase;
import com.fulfillment.domain.OrderStatus;
import com.fulfillment.order.CreateOrderRequest;
import com.fulfillment.order.OrderLifecycleService;
import com.fulfillment.order.OrderService;
import com.fulfillment.outbox.OutboxRelay;
import com.fulfillment.payment.PaymentWebhookPayload;
import com.fulfillment.payment.PaymentWebhookService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Phase 4 integration tests (Tests 5, 6, 7, 8) against real PostgreSQL 18 + Redis 8.
 * Intentionally no {@code @Transactional}.
 */
class Phase4OutboxAndWorkerIT extends IntegrationTestBase {

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderLifecycleService lifecycleService;

    @Autowired
    private PaymentWebhookService webhookService;

    @Autowired
    private OutboxRelay outboxRelay;

    @Autowired
    private JobExecutor jobExecutor;

    @Autowired
    private JobRepository jobRepository;

    @Autowired
    private RecoverySweeper recoverySweeper;

    @Autowired
    private FakeCarrierClient carrierClient;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private JdbcClient jdbcClient;

    @Autowired
    private TransactionTemplate tx;

    @AfterEach
    void resetCarrier() {
        carrierClient.setFailMode(false);
    }

    @Test
    void test5_redisOutageDuringPaymentStillCompletesAfterRedisReturns() throws Exception {
        String sku = "SKU-OUTBOX-" + UUID.randomUUID();
        insertSku(sku, 5);

        var created = orderService.createOrder(
            "t5-" + UUID.randomUUID(),
            new CreateOrderRequest("t5-cust", List.of(new CreateOrderRequest.OrderLineRequest(sku, 1)))
        );
        UUID orderId = created.order().id();
        var started = lifecycleService.startPayment(orderId);

        // Pause Redis briefly to simulate outage during payment confirmation.
        String containerId = REDIS.getContainerId();
        REDIS.getDockerClient().pauseContainerCmd(containerId).exec();
        try {
            sendSucceededWebhook(started.paymentRef(), started.totalPaise());
            // Relay cannot publish while Redis is paused; outbox row must remain unpublished.
            int published = outboxRelay.publishDue();
            assertEquals(0, published);

            long unpublished = jdbcClient.sql("""
                    SELECT COUNT(*)
                    FROM outbox_events o
                    JOIN jobs j ON j.id = o.job_id
                    WHERE j.order_id = :orderId AND o.published_at IS NULL
                    """)
                .param("orderId", orderId).query(Long.class).single();
            assertTrue(unpublished >= 2, "Expected unpublished outbox rows while Redis is paused");
        } finally {
            REDIS.getDockerClient().unpauseContainerCmd(containerId).exec();
        }

        // Wait for background relay + worker to publish and ship the order.
        awaitOrderStatus(orderId, OrderStatus.SHIPPED, 15_000);
        assertEquals(4, queryInt("SELECT on_hand FROM inventory WHERE sku = ?", sku));
        assertEquals(0, queryInt("SELECT reserved FROM inventory WHERE sku = ?", sku));
    }

    @Test
    void test6_duplicateStreamMessageCreatesExactlyOneShipment() throws Exception {
        String sku = "SKU-DUP-" + UUID.randomUUID();
        insertSku(sku, 5);

        var created = orderService.createOrder(
            "t6-" + UUID.randomUUID(),
            new CreateOrderRequest("t6-cust", List.of(new CreateOrderRequest.OrderLineRequest(sku, 1)))
        );
        UUID orderId = created.order().id();
        var started = lifecycleService.startPayment(orderId);
        sendSucceededWebhook(started.paymentRef(), started.totalPaise());

        awaitOrderStatus(orderId, OrderStatus.SHIPPED, 15_000);

        UUID labelJobId = jdbcClient.sql("""
                SELECT id FROM jobs WHERE order_id = :orderId AND job_type = 'CREATE_SHIPPING_LABEL'
                """)
            .param("orderId", orderId).query(UUID.class).single();

        // Push duplicate stream message for the same job ID and also invoke executor directly.
        redisTemplate.opsForStream().add(
            StreamRecords.string(Map.of("jobId", labelJobId.toString()))
                .withStreamKey("fulfillment:jobs")
        );
        jobExecutor.tryClaimAndExecute(labelJobId);

        Thread.sleep(500);
        long shipments = jdbcClient.sql("SELECT COUNT(*) FROM shipments WHERE order_id = :id")
            .param("id", orderId).query(Long.class).single();
        assertEquals(1, shipments);
        assertEquals(4, queryInt("SELECT on_hand FROM inventory WHERE sku = ?", sku));
        assertEquals(0, queryInt("SELECT reserved FROM inventory WHERE sku = ?", sku));
    }

    @Test
    void test7_failingCarrierMovesJobToDeadAfterFiveAttemptsThenRetrySucceeds() throws Exception {
        String sku = "SKU-DEAD-" + UUID.randomUUID();
        insertSku(sku, 3);
        carrierClient.setFailMode(true);

        var created = orderService.createOrder(
            "t7-" + UUID.randomUUID(),
            new CreateOrderRequest("t7-cust", List.of(new CreateOrderRequest.OrderLineRequest(sku, 1)))
        );
        UUID orderId = created.order().id();
        var started = lifecycleService.startPayment(orderId);
        sendSucceededWebhook(started.paymentRef(), started.totalPaise());

        UUID labelJobId = jdbcClient.sql("""
                SELECT id FROM jobs WHERE order_id = :orderId AND job_type = 'CREATE_SHIPPING_LABEL'
                """)
            .param("orderId", orderId).query(UUID.class).single();

        // Drive 5 attempts deterministically without waiting 5 minutes for exponential backoff.
        for (int guard = 0; guard < 10; guard++) {
            JobRecord current = jobRepository.findById(labelJobId).orElseThrow();
            if (current.status() == JobRecord.JobStatus.DEAD) {
                break;
            }
            if (current.status() == JobRecord.JobStatus.PENDING) {
                jdbcClient.sql("""
                        UPDATE jobs SET next_run_at = NOW() - INTERVAL '1 second'
                        WHERE id = :id AND status = 'PENDING'
                        """)
                    .param("id", labelJobId).update();
                jobExecutor.tryClaimAndExecute(labelJobId);
            } else {
                Thread.sleep(50);
            }
        }

        JobRecord dead = jobRepository.findById(labelJobId).orElseThrow();
        assertEquals(JobRecord.JobStatus.DEAD, dead.status());
        assertEquals(5, dead.attempts());

        // Carrier recovers; manual retry succeeds and ships the order.
        carrierClient.setFailMode(false);
        Boolean retried = tx.execute(status -> jobRepository.retryDeadJob(labelJobId));
        assertEquals(Boolean.TRUE, retried);

        awaitOrderStatus(orderId, OrderStatus.SHIPPED, 15_000);
        JobRecord succeeded = jobRepository.findById(labelJobId).orElseThrow();
        assertEquals(JobRecord.JobStatus.SUCCEEDED, succeeded.status());
    }

    @Test
    void test8_expiredLeaseRecoveredAndOrderShips() throws Exception {
        String sku = "SKU-LEASE-" + UUID.randomUUID();
        insertSku(sku, 3);

        var created = orderService.createOrder(
            "t8-" + UUID.randomUUID(),
            new CreateOrderRequest("t8-cust", List.of(new CreateOrderRequest.OrderLineRequest(sku, 1)))
        );
        UUID orderId = created.order().id();
        var started = lifecycleService.startPayment(orderId);
        sendSucceededWebhook(started.paymentRef(), started.totalPaise());

        UUID labelJobId = jdbcClient.sql("""
                SELECT id FROM jobs WHERE order_id = :orderId AND job_type = 'CREATE_SHIPPING_LABEL'
                """)
            .param("orderId", orderId).query(UUID.class).single();

        // Simulate a crashed worker with an expired lease using separate prepared statements.
        jdbcClient.sql("DELETE FROM shipments WHERE order_id = :orderId")
            .param("orderId", orderId).update();
        jdbcClient.sql("UPDATE orders SET status = 'PAID' WHERE id = :orderId")
            .param("orderId", orderId).update();
        jdbcClient.sql("UPDATE order_reservations SET status = 'CONFIRMED' WHERE order_id = :orderId")
            .param("orderId", orderId).update();
        jdbcClient.sql("UPDATE inventory SET on_hand = 3, reserved = 1 WHERE sku = :sku")
            .param("sku", sku).update();
        jdbcClient.sql("""
                UPDATE jobs
                SET status = 'RUNNING',
                    attempts = 1,
                    lease_until = NOW() - INTERVAL '10 seconds'
                WHERE id = :jobId
                """)
            .param("jobId", labelJobId).update();

        int reclaimed = recoverySweeper.recover();
        assertTrue(reclaimed >= 1, "Expected recovery sweeper to reclaim expired lease");

        awaitOrderStatus(orderId, OrderStatus.SHIPPED, 15_000);
        JobRecord done = jobRepository.findById(labelJobId).orElseThrow();
        assertEquals(JobRecord.JobStatus.SUCCEEDED, done.status());
    }

    private void insertSku(String sku, int onHand) {
        jdbcClient.sql("""
                INSERT INTO inventory (sku, name, unit_price_paise, on_hand, reserved)
                VALUES (:sku, 'Test SKU', 10000, :onHand, 0)
                """)
            .param("sku", sku)
            .param("onHand", onHand)
            .update();
    }

    private void sendSucceededWebhook(String paymentRef, long totalPaise) {
        String eventId = "evt-" + UUID.randomUUID();
        var payload = new PaymentWebhookPayload(
            "fake-pay", eventId, "payment.succeeded", paymentRef, totalPaise, "INR"
        );
        byte[] raw = """
            {"provider":"fake-pay","eventId":"%s","eventType":"payment.succeeded","paymentRef":"%s","amountPaise":%d,"currency":"INR"}
            """.formatted(eventId, paymentRef, totalPaise).trim().getBytes(StandardCharsets.UTF_8);
        webhookService.processVerifiedWebhook(payload, raw);
    }

    private void awaitOrderStatus(UUID orderId, OrderStatus expected, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String current = jdbcClient.sql("SELECT status FROM orders WHERE id = :id")
                .param("id", orderId).query(String.class).single();
            if (expected.name().equals(current)) {
                return;
            }
            Thread.sleep(200);
        }
        String finalStatus = jdbcClient.sql("SELECT status FROM orders WHERE id = :id")
            .param("id", orderId).query(String.class).single();
        assertEquals(expected.name(), finalStatus, "Timed out waiting for order " + orderId + " to reach " + expected);
    }

    private int queryInt(String sql, String sku) {
        return jdbcClient.sql(sql).param(sku).query(Integer.class).single();
    }
}
