package io.github.luc1ferxx.foodbank.fulfilment.dispatch;


/**
 * Who fires a {@link DeliveryTrigger}: the delivery's rider (the rider API), an admin (the simulated rider actions and
 * reassignment) or the system (the order.cancelled consumer). Dispatch names the assigned rider separately when
 * asking the order module to confirm a pickup.
 */
public enum DeliveryActor {
    RIDER,
    ADMIN,
    SYSTEM
}
