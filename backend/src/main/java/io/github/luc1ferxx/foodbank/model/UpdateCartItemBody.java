package io.github.luc1ferxx.foodbank.model;


import io.github.luc1ferxx.foodbank.service.StockService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;


public record UpdateCartItemBody(
        @NotNull
        @PositiveOrZero
        // POST /cart adds one to the line, which must stay within the INTEGER column.
        @Max(StockService.MAX_STOCK)
        Integer quantity,
        String expectedCartId,
        Long expectedCartVersion
) {
}
