package io.github.luc1ferxx.foodbank.exception;


/** A local hot item slot was busy. No order was created and the checkout key rolls back. */
public final class HotItemBusyException extends RuntimeException {

    private static final long serialVersionUID = 1L;


    public HotItemBusyException() {
        super("This item is busy. Retry checkout with the same idempotency key.");
    }
}
