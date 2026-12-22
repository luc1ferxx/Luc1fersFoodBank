package io.github.luc1ferxx.foodbank.model;


import io.github.luc1ferxx.foodbank.exception.BadRequestException;


import java.util.Collections;
import java.util.EnumSet;
import java.util.Set;


/**
 * PLACED -> PAID -> ACCEPTED -> PREPARING -> COMPLETED; PLACED, PAID or ACCEPTED -> CANCELLED. The transitions, with
 * who may make them, are declared in {@link OrderStateMachine}.
 */
public enum OrderStatus {
    PLACED,
    PAID,
    ACCEPTED,
    PREPARING,
    COMPLETED,
    CANCELLED;

    /**
     * The statuses checkout creates an order in. Checkout inserts the order itself, outside {@link OrderStateMachine};
     * these are the machine's initial states (OrderStateMachineTests).
     */
    static final Set<OrderStatus> CHECKOUT_INITIAL_STATES = Collections.unmodifiableSet(EnumSet.of(PLACED, PAID));


    public static OrderStatus normalize(String value) {
        if (value == null || value.isBlank()) {
            throw new BadRequestException("Order status is required");
        }
        try {
            return OrderStatus.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException ex) {
            throw new BadRequestException("Unsupported order status: " + value);
        }
    }


    public static OrderStatus normalizeForCheckout(String value) {
        OrderStatus status = value == null || value.isBlank() ? PLACED : normalize(value);
        if (!CHECKOUT_INITIAL_STATES.contains(status)) {
            throw new BadRequestException("Checkout can only create PLACED or PAID orders");
        }
        return status;
    }


    public String eventType() {
        return switch (this) {
            case PLACED -> "order.created";
            case PAID -> "order.paid";
            case ACCEPTED -> "order.accepted";
            case PREPARING -> "order.preparing";
            case COMPLETED -> "order.completed";
            case CANCELLED -> "order.cancelled";
        };
    }
}
