package com.fulfillment.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fulfillment.IntegrationTestBase;
import com.fulfillment.domain.OrderStatus;
import com.fulfillment.domain.UnprocessableEntityException;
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
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.simple.JdbcClient;

/**
 * Phase 2 integration tests against real PostgreSQL 18 + Redis 8.
 * Intentionally no {@code @Transactional} on any concurrency test.
 */
class Phase2OrdersIT extends IntegrationTestBase {

    @Autowired
    private OrderService orderService;

    @Autowired
    private JdbcClient jdbcClient;

    @Test
    void test1_tenThreadsBuyLastItemExactlyOneWinsRepeatedTwentyTimes() throws Exception {
        for (int round = 0; round < 20; round++) {
            int currentRound = round;
            String sku = "SKU-RACE-" + currentRound;
            jdbcClient.sql("""
                    INSERT INTO inventory (sku, name, unit_price_paise, on_hand, reserved)
                    VALUES (:sku, 'Last Item', 10000, 1, 0)
                    """)
                .param("sku", sku)
                .update();

            int threads = 10;
            CountDownLatch ready = new CountDownLatch(threads);
            CountDownLatch go = new CountDownLatch(1);
            AtomicInteger wins = new AtomicInteger();
            AtomicInteger oos = new AtomicInteger();

            try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    int idx = i;
                    futures.add(pool.submit(() -> {
                        ready.countDown();
                        try {
                            go.await();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException(e);
                        }
                        var req = new CreateOrderRequest(
                            "cust-" + currentRound + "-" + idx,
                            List.of(new CreateOrderRequest.OrderLineRequest(sku, 1))
                        );
                        var res = orderService.createOrder("idem-" + currentRound + "-" + idx, req);
                        if (res.outcome() == OrderService.Outcome.CREATED) {
                            wins.incrementAndGet();
                            assertEquals(OrderStatus.STOCK_RESERVED, res.order().status());
                        } else if (res.outcome() == OrderService.Outcome.OUT_OF_STOCK) {
                            oos.incrementAndGet();
                            assertEquals(OrderStatus.FAILED, res.order().status());
                        }
                    }));
                }
                ready.await();
                go.countDown();
                for (Future<?> f : futures) {
                    f.get();
                }
            }

            assertEquals(1, wins.get(), "Round " + round + ": expected exactly 1 winner");
            assertEquals(9, oos.get(), "Round " + round + ": expected exactly 9 out-of-stock");

            int reserved = jdbcClient.sql("SELECT reserved FROM inventory WHERE sku = :sku")
                .param("sku", sku).query(Integer.class).single();
            int onHand = jdbcClient.sql("SELECT on_hand FROM inventory WHERE sku = :sku")
                .param("sku", sku).query(Integer.class).single();
            assertEquals(1, onHand);
            assertEquals(1, reserved);
        }
    }

    @Test
    void test2_multiItemOrdersInOppositeSkuOrderNeverDeadlock() throws Exception {
        String skuA = "SKU-DL-A-" + UUID.randomUUID();
        String skuB = "SKU-DL-B-" + UUID.randomUUID();
        jdbcClient.sql("""
                INSERT INTO inventory (sku, name, unit_price_paise, on_hand, reserved)
                VALUES (:a, 'Item A', 5000, 100, 0),
                       (:b, 'Item B', 7000, 100, 0)
                """)
            .param("a", skuA)
            .param("b", skuB)
            .update();

        int threads = 10;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int idx = i;
                List<CreateOrderRequest.OrderLineRequest> lines = (idx % 2 == 0)
                    ? List.of(
                        new CreateOrderRequest.OrderLineRequest(skuA, 1),
                        new CreateOrderRequest.OrderLineRequest(skuB, 1))
                    : List.of(
                        new CreateOrderRequest.OrderLineRequest(skuB, 1),
                        new CreateOrderRequest.OrderLineRequest(skuA, 1));
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new RuntimeException(e);
                    }
                    var res = orderService.createOrder(
                        "dl-idem-" + idx + "-" + UUID.randomUUID(),
                        new CreateOrderRequest("dl-cust-" + idx, lines)
                    );
                    if (res.outcome() == OrderService.Outcome.CREATED) {
                        succeeded.incrementAndGet();
                    }
                }));
            }
            ready.await();
            go.countDown();
            for (Future<?> f : futures) {
                f.get();
            }
        }

        assertEquals(threads, succeeded.get());
        int reservedA = jdbcClient.sql("SELECT reserved FROM inventory WHERE sku = :sku")
            .param("sku", skuA).query(Integer.class).single();
        int reservedB = jdbcClient.sql("SELECT reserved FROM inventory WHERE sku = :sku")
            .param("sku", skuB).query(Integer.class).single();
        assertEquals(threads, reservedA);
        assertEquals(threads, reservedB);
    }

    @Test
    void test9_eventLogRejectsUpdateDeleteAndTruncate() {
        var created = orderService.createOrder(
            "audit-idem-" + UUID.randomUUID(),
            new CreateOrderRequest("audit-cust", List.of(new CreateOrderRequest.OrderLineRequest("SKU-KB-001", 1)))
        );
        UUID orderId = created.order().id();

        long count = jdbcClient.sql("SELECT COUNT(*) FROM order_event_logs WHERE order_id = :id")
            .param("id", orderId).query(Long.class).single();
        assertTrue(count >= 2, "Expected CREATED and STOCK_RESERVED events");

        assertThrows(DataAccessException.class, () ->
            jdbcClient.sql("UPDATE order_event_logs SET actor = 'TAMPERED' WHERE order_id = :id")
                .param("id", orderId).update()
        );
        assertThrows(DataAccessException.class, () ->
            jdbcClient.sql("DELETE FROM order_event_logs WHERE order_id = :id")
                .param("id", orderId).update()
        );
        assertThrows(DataAccessException.class, () ->
            jdbcClient.sql("TRUNCATE TABLE order_event_logs").update()
        );
    }

    @Test
    void idempotencyReplayAndMismatchAndUnknownSku() {
        String key = "idem-check-" + UUID.randomUUID();
        var req = new CreateOrderRequest(
            "idem-cust",
            List.of(new CreateOrderRequest.OrderLineRequest("SKU-MS-002", 1))
        );
        var first = orderService.createOrder(key, req);
        assertEquals(OrderService.Outcome.CREATED, first.outcome());

        var replay = orderService.createOrder(key, req);
        assertEquals(OrderService.Outcome.REPLAY, replay.outcome());
        assertEquals(first.order().id(), replay.order().id());

        var differentReq = new CreateOrderRequest(
            "idem-cust",
            List.of(new CreateOrderRequest.OrderLineRequest("SKU-MS-002", 2))
        );
        assertThrows(UnprocessableEntityException.class, () -> orderService.createOrder(key, differentReq));

        var unknownSkuReq = new CreateOrderRequest(
            "idem-cust",
            List.of(new CreateOrderRequest.OrderLineRequest("SKU-DOES-NOT-EXIST", 1))
        );
        assertThrows(UnprocessableEntityException.class, () ->
            orderService.createOrder("unknown-" + UUID.randomUUID(), unknownSkuReq));
    }
}
