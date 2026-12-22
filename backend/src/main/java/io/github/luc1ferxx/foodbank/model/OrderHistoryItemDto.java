package io.github.luc1ferxx.foodbank.model;


import com.fasterxml.jackson.annotation.JsonInclude;
import io.github.luc1ferxx.foodbank.entity.OrderHistoryItemEntity;


import java.math.BigDecimal;


/**
 * @param currency the ISO 4217 currency of {@code price}, the order's currency. Null only in lines read back from the
 *                 merchant inbox, which keeps them as order events carry them (messaging.OrderEventItem): without a
 *                 currency of their own.
 */
public record OrderHistoryItemDto(
        Long id,
        Long menuItemId,
        Long restaurantId,
        BigDecimal price,
        @JsonInclude(JsonInclude.Include.NON_NULL)
        String currency,
        Integer quantity,
        String menuItemName,
        String menuItemDescription,
        String menuItemImageUrl
) {

    public OrderHistoryItemDto(OrderHistoryItemEntity entity) {
        this(
                entity.id(),
                entity.menuItemId(),
                entity.restaurantId(),
                entity.price(),
                entity.currency(),
                entity.quantity(),
                entity.menuItemName(),
                entity.menuItemDescription(),
                entity.menuItemImageUrl()
        );
    }
}
