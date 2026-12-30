package com.fulfillment.domain;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class OrderStatusTest {

    @Test
    void enforcesExactTransitionMatrix() {
        Map<OrderStatus, Set<OrderStatus>> expected = new EnumMap<>(OrderStatus.class);
        expected.put(OrderStatus.CREATED, EnumSet.of(
            OrderStatus.STOCK_RESERVED, OrderStatus.FAILED, OrderStatus.CANCELLED));
        expected.put(OrderStatus.STOCK_RESERVED, EnumSet.of(
            OrderStatus.PAYMENT_PENDING, OrderStatus.FAILED, OrderStatus.CANCELLED));
        expected.put(OrderStatus.PAYMENT_PENDING, EnumSet.of(
            OrderStatus.PAID, OrderStatus.FAILED, OrderStatus.CANCELLED));
        expected.put(OrderStatus.PAID, EnumSet.of(OrderStatus.SHIPPED));
        expected.put(OrderStatus.SHIPPED, EnumSet.noneOf(OrderStatus.class));
        expected.put(OrderStatus.FAILED, EnumSet.noneOf(OrderStatus.class));
        expected.put(OrderStatus.CANCELLED, EnumSet.noneOf(OrderStatus.class));

        for (OrderStatus from : OrderStatus.values()) {
            Set<OrderStatus> allowed = expected.get(from);
            assertEquals(allowed, from.allowedTransitions(), "Mismatch for " + from);
            assertEquals(allowed.isEmpty(), from.isTerminal(), "Terminal flag mismatch for " + from);

            for (OrderStatus to : OrderStatus.values()) {
                boolean shouldAllow = allowed.contains(to);
                assertEquals(shouldAllow, from.canTransitionTo(to),
                    "Transition " + from + " -> " + to + " expected " + shouldAllow);
                if (!shouldAllow) {
                    assertThrows(InvalidStateTransitionException.class, () -> from.requireTransitionTo(to));
                }
            }
            assertFalse(from.canTransitionTo(null));
        }
    }

    @Test
    void terminalStatesRejectAllOutgoingTransitions() {
        assertTrue(OrderStatus.SHIPPED.isTerminal());
        assertTrue(OrderStatus.FAILED.isTerminal());
        assertTrue(OrderStatus.CANCELLED.isTerminal());
        assertFalse(OrderStatus.CREATED.isTerminal());
        assertFalse(OrderStatus.STOCK_RESERVED.isTerminal());
        assertFalse(OrderStatus.PAYMENT_PENDING.isTerminal());
        assertFalse(OrderStatus.PAID.isTerminal());
    }
}
