package io.github.luc1ferxx.foodbank;

import io.github.luc1ferxx.foodbank.entity.CartEntity;
import io.github.luc1ferxx.foodbank.entity.CustomerEntity;
import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.model.CartDto;
import io.github.luc1ferxx.foodbank.model.OrderDto;
import io.github.luc1ferxx.foodbank.repository.CartRepository;
import io.github.luc1ferxx.foodbank.repository.CustomerRepository;
import io.github.luc1ferxx.foodbank.entity.MenuItemEntity;
import io.github.luc1ferxx.foodbank.entity.OrderItemEntity;
import io.github.luc1ferxx.foodbank.repository.MenuItemRepository;
import io.github.luc1ferxx.foodbank.repository.OrderItemRepository;
import io.github.luc1ferxx.foodbank.repository.OrderRepository;
import io.github.luc1ferxx.foodbank.service.CartExpectation;
import io.github.luc1ferxx.foodbank.service.CartService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.DefaultTransactionDefinition;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class CartConcurrencyTests {

    @Container
    static PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("onlineorder")
            .withUsername("postgres")
            .withPassword("secret");

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/demo");
        registry.add("spring.cache.type", () -> "none");
        registry.add("app.kafka.enabled", () -> "false");
        registry.add("app.outbox.publisher-enabled", () -> "false");
        registry.add("app.cleanup.enabled", () -> "false");
        registry.add("app.security.rate-limit.enabled", () -> "false");
    }

    @Autowired
    private CartService cartService;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private CartRepository cartRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderItemRepository orderItemRepository;

    @Autowired
    private MenuItemRepository menuItemRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    private final ExecutorService executorService = Executors.newFixedThreadPool(2);

    @AfterEach
    void tearDown() {
        executorService.shutdownNow();
    }

    /**
     * A reader sees the old cart row, then waits for the writer's table lock before it can read the lines.
     * The edit commits in between, so the read pairs the old total and version with the new quantity. Nobody can
     * buy or change that mix: the version is the old one. Check both the ordinary GET and the forced primary
     * refresh after a conflict.
     */
    @Test
    void cartReads_whenAnEditCommitsBetweenStatements_shouldCarryAVersionThatNoWriteAccepts() throws Exception {
        for (boolean latest : List.of(false, true)) {
            Long customer = createCustomerWithOneItemInCart().customerId();
            CartDto before = cartService.getCart(customer);
            TransactionStatus writer = transactionManager.getTransaction(new DefaultTransactionDefinition());
            Future<CartDto> read;
            try {
                jdbcTemplate.execute("LOCK TABLE order_items IN ACCESS EXCLUSIVE MODE");
                cartService.updateOrderItemQuantity(customer, before.orderItems().getFirst().orderItemId(), 3);
                read = executorService.submit(() ->
                        latest ? cartService.getLatestCart(customer) : cartService.getCart(customer));
                // A separate connection observes the wait, without the writer's cached pg_stat_activity snapshot.
                executorService.submit(() -> {
                    PostgresRowLocks.awaitLockWaiters(jdbcTemplate, 1, "the read never reached the lines");
                    return null;
                }).get(15, TimeUnit.SECONDS);
                transactionManager.commit(writer);
            } finally {
                if (!writer.isCompleted()) {
                    transactionManager.rollback(writer);
                }
            }
            CartDto mixed = read.get(10, TimeUnit.SECONDS);
            Assertions.assertEquals(3, mixed.orderItems().getFirst().quantity(), "the lines are the edit's");
            Assertions.assertEquals(before.totalPrice(), mixed.totalPrice());
            Assertions.assertEquals(before.cartVersion(), mixed.cartVersion());
            CartExpectation confirmed = CartExpectation.edit(mixed.cartId(), mixed.cartVersion());
            Long line = mixed.orderItems().getFirst().orderItemId();
            for (Executable write : List.<Executable>of(
                    () -> cartService.placeOrder(customer, "mixed", confirmed),
                    () -> cartService.addMenuItemToCart(customer, 1, false, confirmed, "mixed"),
                    () -> cartService.updateOrderItemQuantity(customer, line, 5, confirmed),
                    () -> cartService.updateOrderItemQuantity(customer, line, 0, confirmed),
                    () -> cartService.clearCart(customer, confirmed))) {
                Assertions.assertEquals(CartService.CART_CHANGED,
                        Assertions.assertThrows(ConflictException.class, write).getCode());
            }
            CartDto after = cartService.getCart(customer);
            Assertions.assertEquals(before.cartVersion() + 1, after.cartVersion());
            Assertions.assertEquals(3, after.orderItems().getFirst().quantity());
        }
    }

    /** A version is checked against the row as it stood when checkout acquired its lock. */
    @Test
    void checkoutQueuedBehindAnEdit_shouldRejectTheOldVersionAndLeaveTheNewCart() throws Exception {
        TestCustomer buyer = createCustomerWithOneItemInCart();
        CartDto before = cartService.getCart(buyer.customerId());
        try (ExecutorService workers = Executors.newFixedThreadPool(3);
             PostgresRowLocks.RowLockHolder row = PostgresRowLocks.holdRowLock(
                     workers, transactionManager, jdbcTemplate, "carts", buyer.cartId())) {
            Future<Void> edit = row.queue(() -> {
                cartService.updateOrderItemQuantity(buyer.customerId(), before.orderItems().getFirst().orderItemId(), 2);
                return null;
            });
            Future<OrderDto> checkout = row.queue(() ->
                    cartService.placeOrder(buyer.customerId(), "before-edit",
                            new CartExpectation(before.cartId(), before.cartVersion())));
            row.release();
            edit.get(10, TimeUnit.SECONDS);
            ExecutionException failure = Assertions.assertThrows(ExecutionException.class,
                    () -> checkout.get(10, TimeUnit.SECONDS));
            ConflictException conflict = Assertions.assertInstanceOf(ConflictException.class, failure.getCause());
            Assertions.assertEquals(CartService.CART_CHANGED, conflict.getCode());
            Assertions.assertEquals(0, countTotalIdempotencyRequests(buyer.customerId()));
            Assertions.assertTrue(orderRepository.findAllByCustomerIdOrderByCreatedAtDesc(buyer.customerId()).isEmpty());
            Assertions.assertEquals(2, cartService.getCart(buyer.customerId()).orderItems().getFirst().quantity());
        }
    }

    @Test
    void addsQueuedOnTheSameVersion_shouldReplayTheSameKeyAndRejectADifferentKey() throws Exception {
        for (boolean sameKey : List.of(true, false)) {
            TestCustomer buyer = createCustomerWithOneItemInCart();
            CartDto before = cartService.getCart(buyer.customerId());
            CartExpectation expected = CartExpectation.edit(before.cartId(), before.cartVersion());
            try (ExecutorService workers = Executors.newFixedThreadPool(3);
                 PostgresRowLocks.RowLockHolder row = PostgresRowLocks.holdRowLock(
                         workers, transactionManager, jdbcTemplate, "carts", buyer.cartId())) {
                Future<Void> first = row.queue(() -> {
                    cartService.addMenuItemToCart(buyer.customerId(), 1, false, expected, "first");
                    return null;
                });
                Future<Void> second = row.queue(() -> {
                    cartService.addMenuItemToCart(buyer.customerId(), 1, false, expected, sameKey ? "first" : "second");
                    return null;
                });
                row.release();
                first.get(10, TimeUnit.SECONDS);
                if (sameKey) {
                    second.get(10, TimeUnit.SECONDS);
                } else {
                    ExecutionException failure = Assertions.assertThrows(ExecutionException.class,
                            () -> second.get(10, TimeUnit.SECONDS));
                    ConflictException rejected = Assertions.assertInstanceOf(ConflictException.class, failure.getCause());
                    Assertions.assertEquals(CartService.CART_CHANGED, rejected.getCode());
                }
                CartDto after = cartService.getCart(buyer.customerId());
                Assertions.assertEquals(2, after.orderItems().getFirst().quantity());
                Assertions.assertEquals(before.cartVersion() + 1, after.cartVersion());
                Assertions.assertEquals(1, countTotalIdempotencyRequests(buyer.customerId()));
            }
        }
    }

    @Test
    void checkoutWithSameIdempotencyKey_whenCalledConcurrently_shouldReuseOneOrder() throws Exception {
        TestCustomer testCustomer = createCustomerWithOneItemInCart();
        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);

        Future<OrderDto> firstAttempt = executorService.submit(() -> coordinatedCheckout(testCustomer.customerId(), "shared-key", readyLatch, startLatch));
        Future<OrderDto> secondAttempt = executorService.submit(() -> coordinatedCheckout(testCustomer.customerId(), "shared-key", readyLatch, startLatch));

        Assertions.assertTrue(readyLatch.await(5, TimeUnit.SECONDS));
        startLatch.countDown();

        OrderDto firstOrder = firstAttempt.get(5, TimeUnit.SECONDS);
        OrderDto secondOrder = secondAttempt.get(5, TimeUnit.SECONDS);

        Assertions.assertEquals(firstOrder.id(), secondOrder.id());
        Assertions.assertEquals(1, orderRepository.findAllByCustomerIdOrderByCreatedAtDesc(testCustomer.customerId()).size());
        Assertions.assertEquals(1, countIdempotencyRequests(testCustomer.customerId(), "shared-key"));
        Assertions.assertEquals(1, countOutboxEventsForOrder(firstOrder.id()));
        Assertions.assertTrue(orderItemRepository.getAllByCartId(testCustomer.cartId()).isEmpty());
    }

    @Test
    void checkoutWithSameIdempotencyKey_whenRetriedSequentially_shouldReuseExistingOrderAndOutboxEvent() {
        TestCustomer testCustomer = createCustomerWithOneItemInCart();

        OrderDto firstOrder = cartService.checkoutWithIdempotency(testCustomer.customerId(), "PLACED", "sequential-key", "checkout-request");
        OrderDto retriedOrder = cartService.checkoutWithIdempotency(testCustomer.customerId(), "PLACED", "sequential-key", "checkout-request");

        Assertions.assertEquals(firstOrder.id(), retriedOrder.id());
        Assertions.assertEquals(1, orderRepository.findAllByCustomerIdOrderByCreatedAtDesc(testCustomer.customerId()).size());
        Assertions.assertEquals(1, countIdempotencyRequests(testCustomer.customerId(), "sequential-key"));
        Assertions.assertEquals(1, countOutboxEventsForOrder(firstOrder.id()));
        Assertions.assertTrue(orderItemRepository.getAllByCartId(testCustomer.cartId()).isEmpty());
    }

    @Test
    void checkoutWithDifferentIdempotencyKeys_whenCalledConcurrently_shouldOnlyCreateOneOrder() throws Exception {
        TestCustomer testCustomer = createCustomerWithOneItemInCart();
        CountDownLatch readyLatch = new CountDownLatch(2);
        CountDownLatch startLatch = new CountDownLatch(1);

        Future<OrderDto> firstAttempt = executorService.submit(() -> coordinatedCheckout(testCustomer.customerId(), "key-a", readyLatch, startLatch));
        Future<OrderDto> secondAttempt = executorService.submit(() -> coordinatedCheckout(testCustomer.customerId(), "key-b", readyLatch, startLatch));

        Assertions.assertTrue(readyLatch.await(5, TimeUnit.SECONDS));
        startLatch.countDown();

        List<Future<OrderDto>> attempts = List.of(firstAttempt, secondAttempt);
        int successCount = 0;
        int badRequestCount = 0;
        Long successfulOrderId = null;
        for (Future<OrderDto> attempt : attempts) {
            try {
                OrderDto order = attempt.get(5, TimeUnit.SECONDS);
                successCount++;
                successfulOrderId = order.id();
            } catch (ExecutionException ex) {
                Assertions.assertInstanceOf(BadRequestException.class, ex.getCause());
                badRequestCount++;
            }
        }

        Assertions.assertEquals(1, successCount);
        Assertions.assertEquals(1, badRequestCount);
        Assertions.assertNotNull(successfulOrderId);
        Assertions.assertEquals(1, orderRepository.findAllByCustomerIdOrderByCreatedAtDesc(testCustomer.customerId()).size());
        Assertions.assertEquals(1, countTotalIdempotencyRequests(testCustomer.customerId()));
        Assertions.assertEquals(1, countOutboxEventsForOrder(successfulOrderId));
        Assertions.assertTrue(orderItemRepository.getAllByCartId(testCustomer.cartId()).isEmpty());
    }

    /**
     * DELETE /cart racing an add of another restaurant's item: the cart row lock serializes them, so either the clear
     * ran first and the add succeeded (the cart holds only the new item), or the add ran first, was refused with
     * CART_RESTAURANT_CONFLICT, and the clear emptied the cart. The total always matches the lines.
     */
    @Test
    void clearCartAndAddFromAnotherRestaurant_whenCalledConcurrently_shouldSerializeOnTheCartLock() throws Exception {
        Long otherRestaurantItemId = jdbcTemplate.queryForObject("""
                SELECT MIN(id) FROM menu_items
                WHERE restaurant_id <> (SELECT restaurant_id FROM menu_items WHERE id = 1)
                """, Long.class);
        MenuItemEntity otherRestaurantItem = menuItemRepository.findById(otherRestaurantItemId).orElseThrow();
        for (int round = 0; round < 10; round++) {
            TestCustomer testCustomer = createCustomerWithOneItemInCart();
            CountDownLatch startLatch = new CountDownLatch(1);

            Future<Boolean> add = executorService.submit(() -> {
                startLatch.await(5, TimeUnit.SECONDS);
                try {
                    cartService.addMenuItemToCart(testCustomer.customerId(), otherRestaurantItemId);
                    return true;
                } catch (ConflictException ex) {
                    Assertions.assertEquals(CartService.CART_RESTAURANT_CONFLICT, ex.getCode());
                    return false;
                }
            });
            Future<?> clear = executorService.submit(() -> {
                startLatch.await(5, TimeUnit.SECONDS);
                cartService.clearCart(testCustomer.customerId());
                return null;
            });
            startLatch.countDown();
            boolean added = add.get(10, TimeUnit.SECONDS);
            clear.get(10, TimeUnit.SECONDS);

            List<OrderItemEntity> lines = orderItemRepository.getAllByCartId(testCustomer.cartId());
            BigDecimal total = cartRepository.getByCustomerId(testCustomer.customerId()).totalPrice();
            if (added) {
                Assertions.assertEquals(1, lines.size(), "the clear ran first, then the add");
                Assertions.assertEquals(otherRestaurantItemId, lines.get(0).menuItemId());
                Assertions.assertEquals(0, otherRestaurantItem.price().compareTo(total));
            } else {
                Assertions.assertEquals(List.of(), lines, "the add was refused first, then the clear emptied the cart");
                Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(total));
            }
        }
    }


    @Test
    void clearCart_whenRepeated_shouldLeaveAnEmptyCartWithAZeroTotal() {
        TestCustomer testCustomer = createCustomerWithOneItemInCart();

        cartService.clearCart(testCustomer.customerId());
        cartService.clearCart(testCustomer.customerId());

        Assertions.assertTrue(orderItemRepository.getAllByCartId(testCustomer.cartId()).isEmpty());
        Assertions.assertEquals(0, BigDecimal.ZERO.compareTo(
                cartRepository.getByCustomerId(testCustomer.customerId()).totalPrice()));
    }


    private OrderDto coordinatedCheckout(
            Long customerId,
            String idempotencyKey,
            CountDownLatch readyLatch,
            CountDownLatch startLatch
    ) throws Exception {
        readyLatch.countDown();
        Assertions.assertTrue(startLatch.await(5, TimeUnit.SECONDS));
        return cartService.checkoutWithIdempotency(customerId, "PLACED", idempotencyKey, "checkout-request");
    }

    private TestCustomer createCustomerWithOneItemInCart() {
        long suffix = System.nanoTime();
        LocalDateTime now = LocalDateTime.now();
        CustomerEntity customer = customerRepository.save(new CustomerEntity(
                null,
                "concurrency-" + suffix + "@example.com",
                "{noop}demo123",
                true,
                "Concurrency",
                "Test",
                "ACTIVE",
                true,
                0,
                null,
                null,
                now,
                now
        ));
        CartEntity cart = cartRepository.save(new CartEntity(null, customer.id(), BigDecimal.ZERO, "USD"));
        MenuItemEntity menuItem = menuItemRepository.findById(1L).orElseThrow();
        orderItemRepository.save(new OrderItemEntity(null, menuItem.id(), cart.id(), menuItem.price(), 1, "USD"));
        cartRepository.updateTotal(cart.id(), menuItem.price(), menuItem.currency());
        return new TestCustomer(customer.id(), cart.id());
    }

    private long countIdempotencyRequests(Long customerId, String idempotencyKey) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_requests WHERE customer_id = ? AND idempotency_key = ?",
                Long.class,
                customerId,
                idempotencyKey
        );
        return count == null ? 0 : count;
    }

    private long countTotalIdempotencyRequests(Long customerId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_requests WHERE customer_id = ?",
                Long.class,
                customerId
        );
        return count == null ? 0 : count;
    }

    private long countOutboxEventsForOrder(Long orderId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_type = 'ORDER' AND aggregate_id = ?",
                Long.class,
                orderId
        );
        return count == null ? 0 : count;
    }

    private record TestCustomer(Long customerId, Long cartId) {
    }
}
