package io.github.luc1ferxx.foodbank.entity;


import org.springframework.data.annotation.Id;
import org.springframework.data.relational.core.mapping.Column;
import org.springframework.data.relational.core.mapping.Table;


import io.github.luc1ferxx.foodbank.money.Money;


import java.math.BigDecimal;


/**
 * @param currency the ISO 4217 currency of the cart's lines and total; an empty cart keeps the currency it last had
 */
@Table("carts")
public record CartEntity(
        @Id
        @Column("id")
        Long id,
        @Column("customer_id")
        Long customerId,
        @Column("total_price")
        BigDecimal totalPrice,
        @Column("currency")
        String currency,
        @Column("cart_version")
        long cartVersion
) {

    public CartEntity(Long id, Long customerId, BigDecimal totalPrice, String currency) {
        this(id, customerId, totalPrice, currency, 0L);
    }


    public Money total() {
        return Money.of(totalPrice, currency);
    }
}
