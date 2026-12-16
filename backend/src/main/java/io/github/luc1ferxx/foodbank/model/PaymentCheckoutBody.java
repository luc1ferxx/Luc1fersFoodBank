package io.github.luc1ferxx.foodbank.model;


import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.PositiveOrZero;


public record PaymentCheckoutBody(
        String cardholderName,
        String cardNumber,
        String expiry,
        String cvv,
        String expectedCartId,
        @PositiveOrZero @Max(9007199254740991L)
        Long expectedCartVersion
) {
    public PaymentCheckoutBody(String cardholderName, String cardNumber, String expiry, String cvv) {
        this(cardholderName, cardNumber, expiry, cvv, null, null);
    }

    public PaymentCheckoutBody(String cardholderName, String cardNumber, String expiry, String cvv, Long version) {
        this(cardholderName, cardNumber, expiry, cvv, null, version);
    }
}
