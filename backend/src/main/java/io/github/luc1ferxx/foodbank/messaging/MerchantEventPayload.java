package io.github.luc1ferxx.foodbank.messaging;


import com.fasterxml.jackson.annotation.JsonCreator;


import java.time.LocalDateTime;


/**
 * @param paidAt          when the order was paid (the order.paid event time). The accept timeout runs from the
 *                        envelope's occurredAt, when the inbox received the order (never before this)
 * @param acceptBy        deadline fixed by the inbox in v2, absent if disabled. V1 has no such field.
 * @param activeMerchants active merchant accounts of the restaurant when the inbox received the order (at least 1)
 */
public record MerchantEventPayload(
        Long orderId,
        Long restaurantId,
        LocalDateTime paidAt,
        Integer activeMerchants,
        LocalDateTime acceptBy
) {
    @JsonCreator
    public MerchantEventPayload {
    }


    public MerchantEventPayload(Long orderId, Long restaurantId, LocalDateTime paidAt, Integer activeMerchants) {
        this(orderId, restaurantId, paidAt, activeMerchants, null);
    }

}
