package com.fulfillment.payment;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fulfillment.IntegrationTestBase;
import com.fulfillment.domain.ConflictException;
import com.fulfillment.domain.OrderStatus;
import com.fulfillment.domain.UnprocessableEntityException;
import com.fulfillment.order.CreateOrderRequest;
import com.fulfillment.order.OrderExpirySweeper;
import com.fulfillment.order.OrderLifecycleService;
import com.fulfillment.order.OrderService;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Phase 3 integration tests (Tests 3 and 4 plus webhook validation/edge cases).
 * Intentionally no {@code @Transactional}.
 */
class Phase3PaymentsAndWebhooksIT extends IntegrationTestBase {

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderLifecycleService lifecycleService;

    @Autowired
    private OrderExpirySweeper expirySweeper;

    @Autowired
    private PaymentWebhookService webhookService;

    @Autowired
    private HmacWebhookVerifier hmacVerifier;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void test3_sameWebhookFromTenThreadsCreatesOneEventOneTransitionOneJobPerType() throws Exception {
        var created = orderService.createOrder(
            "wh-race-" + UUID.randomUUID(),
            new CreateOrderRequest("wh-cust", List.of(new CreateOrderRequest.OrderLineRequest("SKU-MN-003", 1)))
        );
        UUID orderId = created.order().id();
        var started = lifecycleService.startPayment(orderId);

        String eventId = "evt-" + UUID.randomUUID();
        var payload = new PaymentWebhookPayload(
            "fake-pay", eventId, "payment.succeeded", started.paymentRef(), started.totalPaise(), "INR"
        );
        byte[] raw = """
            {"provider":"fake-pay","eventId":"%s","eventType":"payment.succeeded","paymentRef":"%s","amountPaise":%d,"currency":"INR"}
            """.formatted(eventId, started.paymentRef(), started.totalPaise()).trim().getBytes(StandardCharsets.UTF_8);

        int threads = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger applied = new AtomicInteger();
        AtomicInteger duplicates = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    var res = webhookService.processVerifiedWebhook(payload, raw);
                    if ("APPLIED_PAID".equals(res.outcome())) {
                        applied.incrementAndGet();
                    } else if ("DUPLICATE".equals(res.outcome())) {
                        duplicates.incrementAndGet();
                    }
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertEquals(1, applied.get());
        assertEquals(9, duplicates.get());

        long eventRows = jdbcClient.sql("SELECT COUNT(*) FROM payment_events WHERE order_id = :id")
            .param("id", orderId).query(Long.class).single();
        assertEquals(1, eventRows);

        long paidTransitions = jdbcClient.sql(
            "SELECT COUNT(*) FROM order_event_logs WHERE order_id = :id AND to_status = 'PAID'")
            .param("id", orderId).query(Long.class).single();
        assertEquals(1, paidTransitions);

        long labelJobs = jdbcClient.sql(
            "SELECT COUNT(*) FROM jobs WHERE order_id = :id AND job_type = 'CREATE_SHIPPING_LABEL'")
            .param("id", orderId).query(Long.class).single();
        long notifJobs = jdbcClient.sql(
            "SELECT COUNT(*) FROM jobs WHERE order_id = :id AND job_type = 'SEND_NOTIFICATION'")
            .param("id", orderId).query(Long.class).single();
        assertEquals(1, labelJobs);
        assertEquals(1, notifJobs);
    }

    @Test
    void test4_paymentRacingExpiryEndsConsistently() throws Exception {
        String sku = "SKU-EXP-" + UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO inventory (sku, name, unit_price_paise, on_hand, reserved)
                VALUES (:sku, 'Expiry Race Item', 50000, 1, 0)
                """)
            .param("sku", sku)
            .update();

        var created = orderService.createOrder(
            "exp-race-" + UUID.randomUUID(),
            new CreateOrderRequest("exp-cust", List.of(new CreateOrderRequest.OrderLineRequest(sku, 1)))
        );
        UUID orderId = created.order().id();
        var started = lifecycleService.startPayment(orderId);

        // Force order to be already expired right as payment webhook arrives.
        jdbcClient.sql("UPDATE orders SET expires_at = NOW() - INTERVAL '1 minute' WHERE id = :id")
            .param("id", orderId).update();

        String eventId = "evt-exp-" + UUID.randomUUID();
        var payload = new PaymentWebhookPayload(
            "fake-pay", eventId, "payment.succeeded", started.paymentRef(), started.totalPaise(), "INR"
        );
        byte[] raw = """
            {"provider":"fake-pay","eventId":"%s","eventType":"payment.succeeded","paymentRef":"%s","amountPaise":%d,"currency":"INR"}
            """.formatted(eventId, started.paymentRef(), started.totalPaise()).trim().getBytes(StandardCharsets.UTF_8);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newFixedThreadPool(2)) {
            Future<?> f1 = pool.submit(() -> {
                ready.countDown();
                try { go.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                expirySweeper.sweepExpiredOrders();
            });
            Future<?> f2 = pool.submit(() -> {
                ready.countDown();
                try { go.await(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                webhookService.processVerifiedWebhook(payload, raw);
            });
            ready.await();
            go.countDown();
            f1.get();
            f2.get();
        }

        OrderStatus finalStatus = OrderStatus.valueOf(
            jdbcClient.sql("SELECT status FROM orders WHERE id = :id").param("id", orderId).query(String.class).single()
        );
        int reserved = jdbcClient.sql("SELECT reserved FROM inventory WHERE sku = :sku")
            .param("sku", sku).query(Integer.class).single();

        if (finalStatus == OrderStatus.PAID) {
            assertEquals(1, reserved, "If PAID won, stock must stay reserved/confirmed");
            long refundJobs = jdbcClient.sql(
                "SELECT COUNT(*) FROM jobs WHERE order_id = :id AND job_type = 'REFUND_PAYMENT'")
                .param("id", orderId).query(Long.class).single();
            assertEquals(0, refundJobs);
        } else if (finalStatus == OrderStatus.CANCELLED) {
            assertEquals(0, reserved, "If CANCELLED won, stock must be released");
            long refundJobs = jdbcClient.sql(
                "SELECT COUNT(*) FROM jobs WHERE order_id = :id AND job_type = 'REFUND_PAYMENT'")
                .param("id", orderId).query(Long.class).single();
            assertEquals(1, refundJobs, "Late success after cancel must enqueue REFUND_PAYMENT");
        } else {
            throw new AssertionError("Unexpected final status: " + finalStatus);
        }
    }

    @Test
    void hmacAndPayloadValidationAndMismatchChecks() {
        byte[] body = "{\"hello\":\"world\"}".getBytes(StandardCharsets.UTF_8);
        String nowTs = String.valueOf(Instant.now().getEpochSecond());
        String sig = hmacVerifier.computeSignatureHex(nowTs, body);
        assertEquals(HmacWebhookVerifier.VerificationResult.VALID, hmacVerifier.verify(nowTs, sig, body));

        String staleTs = String.valueOf(Instant.now().getEpochSecond() - 600);
        String staleSig = hmacVerifier.computeSignatureHex(staleTs, body);
        assertEquals(
            HmacWebhookVerifier.VerificationResult.TIMESTAMP_OUT_OF_WINDOW,
            hmacVerifier.verify(staleTs, staleSig, body)
        );
        assertEquals(
            HmacWebhookVerifier.VerificationResult.INVALID_SIGNATURE,
            hmacVerifier.verify(nowTs, "deadbeef", body)
        );

        var created = orderService.createOrder(
            "val-idem-" + UUID.randomUUID(),
            new CreateOrderRequest("val-cust", List.of(new CreateOrderRequest.OrderLineRequest("SKU-ST-005", 1)))
        );
        var started = lifecycleService.startPayment(created.order().id());

        // Unknown paymentRef -> 422
        assertThrows(UnprocessableEntityException.class, () -> webhookService.processVerifiedWebhook(
            new PaymentWebhookPayload("fake-pay", "evt-unk-" + UUID.randomUUID(), "payment.succeeded", "pay_unknown", 100, "INR"),
            "{}".getBytes(StandardCharsets.UTF_8)
        ));

        // Wrong amount -> 422 and rolled back (no payment_events row)
        String badAmtEvt = "evt-badamt-" + UUID.randomUUID();
        assertThrows(UnprocessableEntityException.class, () -> webhookService.processVerifiedWebhook(
            new PaymentWebhookPayload("fake-pay", badAmtEvt, "payment.succeeded", started.paymentRef(), started.totalPaise() + 1, "INR"),
            "{\"amount\":1}".getBytes(StandardCharsets.UTF_8)
        ));
        long badAmtRows = jdbcClient.sql("SELECT COUNT(*) FROM payment_events WHERE event_id = :id")
            .param("id", badAmtEvt).query(Long.class).single();
        assertEquals(0, badAmtRows);

        // Same eventId with different body -> 409
        String clashEvt = "evt-clash-" + UUID.randomUUID();
        byte[] body1 = "{\"v\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] body2 = "{\"v\":2}".getBytes(StandardCharsets.UTF_8);
        webhookService.processVerifiedWebhook(
            new PaymentWebhookPayload("fake-pay", clashEvt, "payment.failed", started.paymentRef(), started.totalPaise(), "INR"),
            body1
        );
        assertThrows(ConflictException.class, () -> webhookService.processVerifiedWebhook(
            new PaymentWebhookPayload("fake-pay", clashEvt, "payment.failed", started.paymentRef(), started.totalPaise(), "INR"),
            body2
        ));
        assertTrue(jdbcClient.sql("SELECT status FROM orders WHERE id = :id")
            .param("id", created.order().id()).query(String.class).single().equals("FAILED"));
    }
}
