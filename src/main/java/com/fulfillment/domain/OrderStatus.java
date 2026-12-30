package com.fulfillment.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

/**
 * Authoritative lifecycle states and allowed transitions for an order.
 *
 * <pre>
 * CREATED         -> STOCK_RESERVED, FAILED, CANCELLED
 * STOCK_RESERVED  -> PAYMENT_PENDING, FAILED, CANCELLED
 * PAYMENT_PENDING -> PAID, FAILED, CANCELLED
 * PAID            -> SHIPPED
 * SHIPPED         -> (terminal)
 * FAILED          -> (terminal)
 * CANCELLED       -> (terminal)
 * </pre>
 */
public enum OrderStatus {
    CREATED,
    STOCK_RESERVED,
    PAYMENT_PENDING,
    PAID,
    SHIPPED,
    FAILED,
    CANCELLED;

    private static final Map<OrderStatus, Set<OrderStatus>> ALLOWED_TRANSITIONS;

    static {
        EnumMap<OrderStatus, Set<OrderStatus>> map = new EnumMap<>(OrderStatus.class);
        map.put(CREATED, EnumSet.of(STOCK_RESERVED, FAILED, CANCELLED));
        map.put(STOCK_RESERVED, EnumSet.of(PAYMENT_PENDING, FAILED, CANCELLED));
        map.put(PAYMENT_PENDING, EnumSet.of(PAID, FAILED, CANCELLED));
        map.put(PAID, EnumSet.of(SHIPPED));
        map.put(SHIPPED, EnumSet.noneOf(OrderStatus.class));
        map.put(FAILED, EnumSet.noneOf(OrderStatus.class));
        map.put(CANCELLED, EnumSet.noneOf(OrderStatus.class));
        ALLOWED_TRANSITIONS = Map.copyOf(map);
    }

    public boolean canTransitionTo(OrderStatus target) {
        if (target == null) {
            return false;
        }
        return ALLOWED_TRANSITIONS.get(this).contains(target);
    }

    public boolean isTerminal() {
        return ALLOWED_TRANSITIONS.get(this).isEmpty();
    }

    public Set<OrderStatus> allowedTransitions() {
        return Set.copyOf(ALLOWED_TRANSITIONS.get(this));
    }

    public void requireTransitionTo(OrderStatus target) {
        if (!canTransitionTo(target)) {
            throw new InvalidStateTransitionException(this, target);
        }
    }
}
