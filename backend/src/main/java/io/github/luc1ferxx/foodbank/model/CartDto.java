package io.github.luc1ferxx.foodbank.model;


import com.fasterxml.jackson.annotation.JsonProperty;
import io.github.luc1ferxx.foodbank.entity.CartEntity;


import java.math.BigDecimal;
import java.util.List;


/**
 * @param currency the ISO 4217 currency of {@code totalPrice} and of every line
 */
public record CartDto(
        Long id,
        long cartVersion,
        BigDecimal totalPrice,
        String currency,
        List<OrderItemDto> orderItems
) {
    public CartDto(CartEntity entity, List<OrderItemDto> orderItems) {
        this(entity.id(), entity.cartVersion(), entity.totalPrice(), entity.currency(), orderItems);
    }

    /** Preserve the original numeric id for old clients. New clients echo this exact decimal string. */
    @JsonProperty("cart_id")
    public String cartId() {
        return id.toString();
    }
}
