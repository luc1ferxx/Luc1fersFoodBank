package io.github.luc1ferxx.foodbank.repository;


import io.github.luc1ferxx.foodbank.entity.CartEntity;
import org.springframework.data.jdbc.repository.query.Modifying;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.data.repository.ListCrudRepository;


import java.math.BigDecimal;


public interface CartRepository extends ListCrudRepository<CartEntity, Long> {


    CartEntity getByCustomerId(Long customerId);


    @Query("SELECT * FROM carts WHERE customer_id = :customerId FOR UPDATE")
    CartEntity lockByCustomerId(Long customerId);


    /**
     * The last cart write of every change, including a checkout. Even a change that keeps the same total
     * invalidates the previous confirmation.
     */
    @Modifying
    @Query("""
            UPDATE carts SET total_price = :totalPrice, currency = :currency, cart_version = cart_version + 1
            WHERE id = :cartId
            """)
    void updateTotal(Long cartId, BigDecimal totalPrice, String currency);


    /** Before inserting the first line in another currency. The add's updateTotal advances the version once. */
    @Modifying
    @Query("UPDATE carts SET total_price = 0, currency = :currency WHERE id = :cartId")
    void changeEmptyCartCurrency(Long cartId, String currency);
}
