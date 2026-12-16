package io.github.luc1ferxx.foodbank.model;


import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.PositiveOrZero;


/** Optional body for an admin's unpaid checkout. Older clients send no body. */
public record CartCheckoutBody(
        String expectedCartId,
        @PositiveOrZero @Max(9007199254740991L)
        Long expectedCartVersion
) {
}
