package com.fulfillment.domain;

public class InvalidStateTransitionException extends RuntimeException {

    private final OrderStatus from;
    private final OrderStatus to;

    public InvalidStateTransitionException(OrderStatus from, OrderStatus to) {
        super("Invalid order state transition from " + from + " to " + to);
        this.from = from;
        this.to = to;
    }

    public InvalidStateTransitionException(String message) {
        super(message);
        this.from = null;
        this.to = null;
    }

    public OrderStatus getFrom() {
        return from;
    }

    public OrderStatus getTo() {
        return to;
    }
}
