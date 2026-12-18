package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.model.CartDto;
import io.github.luc1ferxx.foodbank.model.OrderDto;
import io.github.luc1ferxx.foodbank.model.OrderHistoryItemDto;
import io.github.luc1ferxx.foodbank.model.OrderItemDto;
import io.github.luc1ferxx.foodbank.model.PaymentCheckoutBody;
import io.github.luc1ferxx.foodbank.service.CartExpectation;
import io.github.luc1ferxx.foodbank.service.CartService;
import io.github.luc1ferxx.foodbank.service.CustomerService;
import io.github.luc1ferxx.foodbank.service.PaymentService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;


import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.List;


/**
 * Checkout with currencies against a real database: a cart and its order are in the currency of their restaurant,
 * with totals summed exactly; the order event carries that currency; an empty cart moves to the currency of the next
 * restaurant; the database refuses a cart line in another currency, an unsupported currency and a yen price with
 * cents. Subclasses pick the database.
 */
@SpringBootTest(properties = {
        "spring.cache.type=none",
        "app.kafka.enabled=false",
        "app.outbox.publisher-enabled=false",
        "app.cleanup.enabled=false",
        "app.security.rate-limit.enabled=false"
})
abstract class AbstractCurrencyCheckoutIntegrationTests {

    private static final PaymentCheckoutBody CARD = new PaymentCheckoutBody("Euro Tester", "4242424242424242", "12/30", "123");

    @Autowired
    private CartService cartService;

    @Autowired
    private PaymentService paymentService;

    @Autowired
    private CustomerService customerService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;


    @Test
    void changingTheCartEvenAtTheSamePrice_shouldRequireConfirmationAndKeepSuccessfulReplaysSafe() {
        long customer = signUp();
        long restaurant = insertRestaurant("EUR");
        long mint = insertMenuItem(restaurant, "Mint", "1.50", "EUR");
        long sugar = insertMenuItem(restaurant, "Sugar", "1.50", "EUR");
        Assertions.assertEquals(0L, cartService.getCart(customer).cartVersion());
        cartService.addMenuItemToCart(customer, mint);
        CartDto original = cartService.getCart(customer);
        Assertions.assertEquals(1L, original.cartVersion(), "changing currency and adding is a single edit");
        long line = original.orderItems().getFirst().orderItemId();
        cartService.updateOrderItemQuantity(customer, line, 1);
        Assertions.assertEquals(original, cartService.getCart(customer));
        cartService.updateOrderItemQuantity(customer, line, 0);
        cartService.updateOrderItemQuantity(customer, line, 0);
        cartService.clearCart(customer);
        Assertions.assertEquals(2L, cartService.getCart(customer).cartVersion(), "no-op deletes keep the version");
        cartService.addMenuItemToCart(customer, sugar);
        CartDto changed = cartService.getLatestCart(customer);
        Assertions.assertEquals(3L, changed.cartVersion());
        Assertions.assertEquals(original.totalPrice(), changed.totalPrice());

        String key = "confirm-" + customer;
        ConflictException conflict = Assertions.assertThrows(ConflictException.class,
                () -> paymentService.payAndCheckout(customer, key, confirm(original)));
        Assertions.assertEquals(CartService.CART_CHANGED, conflict.getCode());
        Assertions.assertEquals(changed, cartService.getCart(customer));
        Assertions.assertEquals(0, countRows("SELECT COUNT(*) FROM orders WHERE customer_id = ?", customer));
        Assertions.assertEquals(0, countRows("SELECT COUNT(*) FROM idempotency_requests WHERE customer_id = ?", customer));

        OrderDto order = paymentService.payAndCheckout(customer, key, confirm(changed));
        Assertions.assertEquals(sugar, order.items().getFirst().menuItemId());
        Assertions.assertEquals(4L, cartService.getCart(customer).cartVersion());
        // The first response was lost. Another device already started a new cart before the retry arrived.
        cartService.addMenuItemToCart(customer, mint);
        CartDto next = cartService.getCart(customer);
        Assertions.assertEquals(order.id(), paymentService.payAndCheckout(customer, key, confirm(changed)).id());
        Assertions.assertThrows(ConflictException.class, () -> paymentService.payAndCheckout(customer, key, confirm(next)));
        Assertions.assertThrows(ConflictException.class, () -> paymentService.payAndCheckout(customer, key, CARD));
        Assertions.assertEquals(next, cartService.getCart(customer));
        Assertions.assertEquals(1, countRows("SELECT COUNT(*) FROM orders WHERE customer_id = ?", customer));
        Assertions.assertEquals(1, countRows("SELECT COUNT(*) FROM order_payments WHERE order_id = ?", order.id()));
        Assertions.assertEquals(1, countRows(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = 'order.paid'", order.id()));
    }


    /** The UI shows the cart a write returns and sends its version with the next write, without reading it again. */
    @Test
    void everyCartWrite_shouldReturnTheCartThatTheNextReadFinds() {
        long customer = signUp();
        long restaurant = insertRestaurant("EUR");
        long mint = insertMenuItem(restaurant, "Mint", "1.50", "EUR");
        long sugar = insertMenuItem(restaurant, "Sugar", "0.20", "EUR");
        long tea = insertMenuItem(insertRestaurant("JPY"), "Tea", "150", "JPY");

        CartExpectation start = seen(cartService.getCart(customer));
        CartDto first = cartService.addMenuItemToCart(customer, mint, false, start, "first");
        Assertions.assertEquals(cartService.getCart(customer), first);
        CartDto second = cartService.addMenuItemToCart(customer, sugar, false, seen(first), "second");
        Assertions.assertEquals(cartService.getCart(customer), second);
        Assertions.assertEquals(List.of(1L, 2L), List.of(first.cartVersion(), second.cartVersion()));
        Assertions.assertEquals(second, cartService.addMenuItemToCart(customer, mint, false, start, "first"),
                "a replay returns the cart as it is now");
        Assertions.assertEquals(List.of("SUCCEEDED"), jdbcTemplate.queryForList(
                "SELECT DISTINCT status FROM idempotency_requests WHERE customer_id = ?", String.class, customer),
                "an add is recorded as done in the transaction that adds");

        long line = second.orderItems().getFirst().orderItemId();
        // With statistics PostgreSQL scans this small table in physical order, where an edited row moves to the end.
        jdbcTemplate.execute("ANALYZE");
        CartDto edited = cartService.updateOrderItemQuantity(customer, line, 3, seen(second));
        Assertions.assertEquals(cartService.getCart(customer), edited);
        Assertions.assertEquals(line, edited.orderItems().getFirst().orderItemId(), "an edited line keeps its place");
        Assertions.assertEquals(edited, cartService.updateOrderItemQuantity(customer, line, 3, seen(edited)));
        CartDto removed = cartService.updateOrderItemQuantity(customer, line, 0, seen(edited));
        Assertions.assertEquals(cartService.getCart(customer), removed);
        Assertions.assertEquals(removed, cartService.updateOrderItemQuantity(customer, line, 0, seen(removed)));

        CartDto switched = cartService.addMenuItemToCart(customer, tea, true, seen(removed), "switch");
        Assertions.assertEquals(cartService.getCart(customer), switched);
        Assertions.assertEquals("JPY", switched.currency());
        Assertions.assertEquals(5L, switched.cartVersion());
    }


    private static CartExpectation seen(CartDto cart) {
        return CartExpectation.edit(cart.cartId(), cart.cartVersion());
    }


    private int countRows(String sql, long id) {
        return jdbcTemplate.queryForObject(sql, Integer.class, id);
    }


    private static PaymentCheckoutBody confirm(CartDto cart) {
        return new PaymentCheckoutBody(CARD.cardholderName(), CARD.cardNumber(), CARD.expiry(), CARD.cvv(),
                cart.cartId(), cart.cartVersion());
    }


    @Test
    void confirmedSwitch_shouldRollBackTheClearOnInsertFailureAndReplayWithoutClearingAgain() {
        long customer = signUp();
        long coffee = insertMenuItem(insertRestaurant("EUR"), "Coffee", "1.50", "EUR");
        long tea = insertMenuItem(insertRestaurant("JPY"), "Tea", "150", "JPY");
        cartService.addMenuItemToCart(customer, coffee);
        CartDto original = cartService.getCart(customer);
        CartExpectation expected = CartExpectation.edit(original.cartId(), original.cartVersion());
        String key = "switch-" + customer;
        // Fail only this test's new line, after the delete and currency change in the real transaction.
        jdbcTemplate.execute("ALTER TABLE order_items ADD CONSTRAINT reject_test_tea CHECK (menu_item_id <> " + tea + ")");
        try {
            RuntimeException failure = Assertions.assertThrows(RuntimeException.class,
                    () -> cartService.addMenuItemToCart(customer, tea, true, expected, key));
            SQLException sql = Assertions.assertInstanceOf(SQLException.class, NestedExceptionUtils.getMostSpecificCause(failure));
            Assertions.assertTrue(sql.getSQLState().startsWith("23"), "expected an integrity constraint violation");
            Assertions.assertEquals(original, cartService.getCart(customer));
            Assertions.assertEquals(0, countRows("SELECT COUNT(*) FROM idempotency_requests WHERE customer_id = ?", customer));
        } finally {
            jdbcTemplate.execute("ALTER TABLE order_items DROP CONSTRAINT reject_test_tea");
        }
        cartService.addMenuItemToCart(customer, tea, true, expected, key);
        CartDto switched = cartService.getCart(customer);
        Assertions.assertEquals("JPY", switched.currency());
        Assertions.assertEquals(1, switched.orderItems().size());
        Assertions.assertEquals(tea, switched.orderItems().getFirst().menuItemId());
        Assertions.assertEquals(original.cartVersion() + 1, switched.cartVersion());

        CartExpectation now = CartExpectation.edit(switched.cartId(), switched.cartVersion());
        cartService.addMenuItemToCart(customer, tea, false, now, "again");
        cartService.addMenuItemToCart(customer, tea, false, now, "again");
        cartService.addMenuItemToCart(customer, tea, true, expected, key);
        Assertions.assertEquals(2, cartService.getCart(customer).orderItems().getFirst().quantity());
        Assertions.assertEquals(switched.cartVersion() + 1, cartService.getCart(customer).cartVersion());
        Assertions.assertThrows(ConflictException.class,
                () -> cartService.addMenuItemToCart(customer, tea, false, expected, key));
        Assertions.assertThrows(ConflictException.class,
                () -> cartService.addMenuItemToCart(customer, coffee, true, expected, key));
        Assertions.assertThrows(ConflictException.class,
                () -> cartService.addMenuItemToCart(customer, tea, true, now, key));
        Assertions.assertEquals(2, countRows("SELECT COUNT(*) FROM idempotency_requests WHERE customer_id = ?", customer));
    }


    @Test
    void anExpectationFromAnotherAccount_shouldFailEvenAtTheSameVersionAndPrice() {
        long alice = signUp();
        long bob = signUp();
        long coffee = insertMenuItem(insertRestaurant("USD"), "Coffee", "2.00", "USD");
        long tea = insertMenuItem(insertRestaurant("USD"), "Tea", "2.00", "USD");
        cartService.addMenuItemToCart(alice, coffee);
        cartService.addMenuItemToCart(bob, coffee);
        CartDto seen = cartService.getCart(alice);
        CartDto other = cartService.getCart(bob);
        Assertions.assertEquals(seen.cartVersion(), other.cartVersion());
        CartExpectation wrong = CartExpectation.edit(seen.cartId(), seen.cartVersion());
        long line = other.orderItems().getFirst().orderItemId();
        List<Runnable> commands = List.of(
                () -> cartService.addMenuItemToCart(bob, coffee, false, wrong, "add"),
                () -> cartService.addMenuItemToCart(bob, tea, true, wrong, "switch"),
                () -> cartService.updateOrderItemQuantity(bob, line, 3, wrong),
                () -> cartService.updateOrderItemQuantity(bob, line, 0, wrong),
                () -> cartService.clearCart(bob, wrong),
                () -> cartService.placeOrder(bob, "place", wrong),
                () -> paymentService.payAndCheckout(bob, "pay", confirm(seen))
        );
        for (Runnable command : commands) {
            ConflictException rejected = Assertions.assertThrows(ConflictException.class, command::run);
            Assertions.assertEquals(CartService.CART_CHANGED, rejected.getCode());
        }
        Assertions.assertEquals(seen, cartService.getCart(alice));
        Assertions.assertEquals(other, cartService.getCart(bob));
        Assertions.assertEquals(0, countRows("SELECT COUNT(*) FROM orders WHERE customer_id = ?", bob));
        Assertions.assertEquals(0, countRows("SELECT COUNT(*) FROM idempotency_requests WHERE customer_id = ?", bob));
    }


    @Test
    void aEuroRestaurant_shouldBeOrderedFromInEuroWithExactTotals() {
        long customerId = signUp();
        long restaurantId = insertRestaurant("EUR");
        long mint = insertMenuItem(restaurantId, "Mint", "0.10", "EUR");
        long sugar = insertMenuItem(restaurantId, "Sugar", "0.20", "EUR");

        for (int i = 0; i < 3; i++) {
            cartService.addMenuItemToCart(customerId, mint);
        }
        cartService.addMenuItemToCart(customerId, sugar);

        // 3 x 0.10 + 0.20, summed exactly at scale 2.
        CartDto cart = cartService.getCart(customerId);
        Assertions.assertEquals(new BigDecimal("0.50"), cart.totalPrice());
        Assertions.assertEquals("EUR", cart.currency());
        Assertions.assertEquals(List.of("EUR", "EUR"), cart.orderItems().stream().map(OrderItemDto::currency).toList());

        OrderDto order = paymentService.payAndCheckout(customerId, "euro-" + System.nanoTime(), CARD);

        Assertions.assertEquals(new BigDecimal("0.50"), order.totalPrice());
        Assertions.assertEquals("EUR", order.currency());
        Assertions.assertEquals(List.of("EUR", "EUR"), order.items().stream().map(OrderHistoryItemDto::currency).toList());
        Assertions.assertEquals("EUR", jdbcTemplate.queryForObject(
                "SELECT currency FROM orders WHERE id = ?", String.class, order.id()));
        Assertions.assertEquals(List.of("EUR"), jdbcTemplate.queryForList(
                "SELECT DISTINCT currency FROM order_history_items WHERE order_id = ?", String.class, order.id()));

        // The order event carries the currency once, for the total and the line prices.
        JsonNode data = objectMapper.readTree(jdbcTemplate.queryForObject(
                "SELECT payload FROM outbox_events WHERE aggregate_id = ? AND event_type = 'order.paid'",
                String.class,
                order.id()
        )).get("data");
        Assertions.assertEquals("EUR", data.get("currency").asString());
        Assertions.assertEquals(0, new BigDecimal("0.50").compareTo(data.get("total_price").decimalValue()));
        Assertions.assertEquals(2, data.get("items").size());
        for (JsonNode item : data.get("items")) {
            Assertions.assertFalse(item.has("currency"), item.toString());
        }

        // The emptied cart keeps its currency.
        CartDto emptied = cartService.getCart(customerId);
        Assertions.assertEquals(new BigDecimal("0.00"), emptied.totalPrice());
        Assertions.assertEquals("EUR", emptied.currency());
    }


    @Test
    void anEmptyCart_shouldTakeTheCurrencyOfTheNextRestaurant() {
        long customerId = signUp();
        long croissant = insertMenuItem(insertRestaurant("EUR"), "Croissant", "3.50", "EUR");
        long bagel = insertMenuItem(insertRestaurant("USD"), "Bagel", "2.25", "USD");

        cartService.addMenuItemToCart(customerId, croissant);
        Assertions.assertEquals("EUR", cartService.getCart(customerId).currency());
        // A second restaurant (here also a second currency) needs an empty cart first.
        ConflictException conflict = Assertions.assertThrows(
                ConflictException.class,
                () -> cartService.addMenuItemToCart(customerId, bagel)
        );
        Assertions.assertEquals(CartService.CART_RESTAURANT_CONFLICT, conflict.getCode());

        cartService.clearCart(customerId);
        cartService.addMenuItemToCart(customerId, bagel);
        cartService.addMenuItemToCart(customerId, bagel);

        CartDto cart = cartService.getCart(customerId);
        Assertions.assertEquals("USD", cart.currency());
        Assertions.assertEquals(new BigDecimal("4.50"), cart.totalPrice());
        Assertions.assertEquals("USD", cart.orderItems().get(0).currency());
    }


    @Test
    void aYenRestaurant_shouldHaveOnlyWholePricesAndBeOrderedFromInYen() {
        long customerId = signUp();
        long restaurantId = insertRestaurant("JPY");
        // The database refuses what Money would reject later, on the customer's add-to-cart or checkout.
        Assertions.assertThrows(DataIntegrityViolationException.class,
                () -> insertMenuItem(restaurantId, "Half Ramen", "950.50", "JPY"));
        Assertions.assertThrows(DataIntegrityViolationException.class, () -> insertRestaurant("BHD"));
        Assertions.assertThrows(DataIntegrityViolationException.class, () -> insertRestaurant("ABC"));
        long ramen = insertMenuItem(restaurantId, "Ramen", "950", "JPY");

        cartService.addMenuItemToCart(customerId, ramen);
        cartService.addMenuItemToCart(customerId, ramen);

        CartDto cart = cartService.getCart(customerId);
        Assertions.assertEquals("JPY", cart.currency());
        Assertions.assertEquals(new BigDecimal("1900.00"), cart.totalPrice());
        OrderDto order = paymentService.payAndCheckout(customerId, "yen-" + System.nanoTime(), CARD);
        Assertions.assertEquals("JPY", order.currency());
        Assertions.assertEquals(new BigDecimal("1900.00"), order.totalPrice());
    }


    @Test
    void theDatabase_shouldRefuseACartLineInAnotherCurrencyThanItsCart() {
        long customerId = signUp();
        long bagel = insertMenuItem(insertRestaurant("USD"), "Bagel", "2.25", "USD");
        long croissant = insertMenuItem(insertRestaurant("EUR"), "Croissant", "3.50", "EUR");
        cartService.addMenuItemToCart(customerId, bagel);
        Long cartId = jdbcTemplate.queryForObject("SELECT id FROM carts WHERE customer_id = ?", Long.class, customerId);

        Assertions.assertThrows(DataIntegrityViolationException.class, () -> jdbcTemplate.update(
                "INSERT INTO order_items (menu_item_id, cart_id, price, quantity, currency) VALUES (?, ?, 3.50, 1, 'EUR')",
                croissant,
                cartId
        ));
        Assertions.assertThrows(DataIntegrityViolationException.class, () -> jdbcTemplate.update(
                "UPDATE carts SET currency = 'EUR' WHERE id = ?", cartId));
        Assertions.assertEquals("USD", cartService.getCart(customerId).currency());
    }


    private long signUp() {
        String email = "currency-" + System.nanoTime() + "@example.com";
        customerService.signUp(email, "secret123", "Currency", "Tester");
        return jdbcTemplate.queryForObject("SELECT id FROM customers WHERE email = ?", Long.class, email);
    }


    private long insertRestaurant(String currency) {
        String name = "Currency Test " + currency + " " + System.nanoTime();
        jdbcTemplate.update("INSERT INTO restaurants (name, currency) VALUES (?, ?)", name, currency);
        return jdbcTemplate.queryForObject("SELECT id FROM restaurants WHERE name = ?", Long.class, name);
    }


    private long insertMenuItem(long restaurantId, String name, String price, String currency) {
        jdbcTemplate.update(
                "INSERT INTO menu_items (restaurant_id, name, price, currency) VALUES (?, ?, ?, ?)",
                restaurantId,
                name,
                new BigDecimal(price),
                currency
        );
        return jdbcTemplate.queryForObject(
                "SELECT id FROM menu_items WHERE restaurant_id = ? AND name = ?",
                Long.class,
                restaurantId,
                name
        );
    }
}
