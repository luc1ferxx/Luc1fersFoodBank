package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.PostgresRowLocks.RowLockHolder;
import io.github.luc1ferxx.foodbank.audit.AuditActor;
import io.github.luc1ferxx.foodbank.entity.MenuItemEntity;
import io.github.luc1ferxx.foodbank.entity.OrderItemEntity;
import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.model.MenuItemStockDto;
import io.github.luc1ferxx.foodbank.model.OrderActor;
import io.github.luc1ferxx.foodbank.model.OrderDto;
import io.github.luc1ferxx.foodbank.model.PaymentCheckoutBody;
import io.github.luc1ferxx.foodbank.service.PaymentService;
import io.github.luc1ferxx.foodbank.service.StockService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.kafka.listener.ListenerExecutionFailedException;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;


import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;


import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


/**
 * Menu item stock on PostgreSQL, with its races. They do not rely on thread timing: the commands queue on the item's
 * row behind {@link PostgresRowLocks} in both orders (alternating rounds), so each serial outcome is reached on every
 * run. The carts are filled before the row is held, since the holder's FOR UPDATE blocks the FOR KEY SHARE that adding
 * a cart line takes through its foreign key. Kafka and the background jobs are off, so nothing else waits on a lock.
 */
@SpringBootTest(properties = {
        "app.stock.hot-item-ids=90001", "app.stock.hot-item-concurrency=1",
        // Sessions live in the MockMvc session instead of Redis.
        "spring.autoconfigure.exclude=" +
                "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration"
})
@AutoConfigureMockMvc
@Testcontainers(disabledWithoutDocker = true)
class StockPostgresIntegrationTests extends AbstractStockIntegrationTests {

    private static final PaymentCheckoutBody CARD_BODY =
            new PaymentCheckoutBody("Stock Tester", "4242424242424242", "12/30", "123");

    private static final int ROUNDS = 4;

    @Container
    static PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements")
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
    private PaymentService paymentService;


    @Test
    void hotItemShedsOnlyFreshOrdersUntilCommitThenAcceptsTheSameKey() throws Exception {
        long restaurant = restaurant();
        long hot = 90001;
        jdbcTemplate.update("""
                INSERT INTO menu_items (id, restaurant_id, name, price, currency, stock_remaining)
                VALUES (?, ?, 'Popular', 4.50, 'USD', 3)
                """, hot, restaurant);
        long normal = shopper(menuItem(restaurant, "Other", 1), 1);
        long replay = shopper(hot, 1);
        Assertions.assertEquals("PAID", payOutcome(replay));
        long holder = shopper(hot, 1);
        Customer waiting = customer("stock-admission-");
        addToCart(waiting.id(), hot, 1);
        String original = cart(waiting.id());
        String key = "stock-retry-" + waiting.id();

        // Returning an order from an inner transactional method is not a commit. A rollback must
        // return the slot without changing inventory or leaving an idempotency record.
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            Assertions.assertEquals("PAID", payOutcome(holder));
            tx.setRollbackOnly();
        });
        Assertions.assertEquals(2, stock(hot));
        Assertions.assertEquals(0, orders(holder));

        try (ExecutorService pool = Executors.newFixedThreadPool(2);
             RowLockHolder row = PostgresRowLocks.holdRowLock(pool, transactionManager, jdbcTemplate, "menu_items", hot)) {
            Future<String> pending = row.queue(() -> payOutcome(holder));
            payAndCheckout(waiting, key)
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                    .andExpect(jsonPath("$.code").value("STOCK_BUSY"));
            Assertions.assertEquals(original, cart(waiting.id()));
            Assertions.assertEquals(0, idempotencyRecords(waiting.id(), key));
            Assertions.assertEquals(0, orders(waiting.id()));
            Assertions.assertEquals("PAID", payOutcome(normal));
            Assertions.assertEquals("PAID", payOutcome(replay));
            Assertions.assertEquals(1, orders(replay));
            row.release();
            Assertions.assertEquals("PAID", pending.get(20, TimeUnit.SECONDS));
        }
        payAndCheckout(waiting, key).andExpect(status().isOk());
        payAndCheckout(waiting, key).andExpect(status().isOk());
        Assertions.assertEquals(1, orders(waiting.id()));
        Assertions.assertEquals(0, stock(hot));
        Assertions.assertEquals(3, markedLines(hot));
    }


    @Test
    void stockPrecheck_shouldUseOneSelectForAnyCartSize() {
        // This container belongs to this class and has no background writers. Take deltas without resetting stats.
        jdbcTemplate.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        long restaurant = restaurant();
        Map<Long, MenuItemEntity> items = new HashMap<>();
        List<OrderItemEntity> lines = new ArrayList<>();
        for (int size : List.of(1, 5, 20)) {
            while (lines.size() < size) {
                long id = menuItem(restaurant, "Limited " + lines.size(), 10);
                MenuItemEntity item = menuItemRepository.findById(id).orElseThrow();
                items.put(id, item);
                lines.add(new OrderItemEntity(null, id, 1L, item.price(), 1, item.currency()));
            }
            new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
                long before = stockReads();
                stockService.requireInStock(lines, items);
                long reads = stockReads() - before;
                System.out.printf("PROBE limited=%d precheck_selects=%d%n", size, reads);
                Assertions.assertEquals(1L, reads, "inventory precheck for " + size + " limited items");
            });
        }
    }


    /**
     * The order in which checkout locks the items must not depend on the plan. An index scan happens to give the ids in
     * order; a sequential scan gives the rows in physical order, where the burger's new version comes after the shake.
     */
    @Test
    void theItemsToTakeFrom_shouldComeInAscendingId_whateverThePlan() {
        long restaurant = restaurant();
        long burger = menuItem(restaurant, "Burger", 5);
        long shake = menuItem(restaurant, "Shake", 5);
        limit(burger, 4);

        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            jdbcTemplate.execute("SET LOCAL enable_indexscan = off; SET LOCAL enable_bitmapscan = off");
            Assertions.assertEquals(List.of(burger, shake),
                    menuItemRepository.findStockLimitedIds(List.of(shake, burger)));
        });
    }


    private long stockReads() {
        return jdbcTemplate.queryForObject("""
                SELECT coalesce(sum(calls), 0) FROM pg_stat_statements
                WHERE query ILIKE 'SELECT %FROM menu_items%'
                """, Long.class);
    }


    /**
     * The last one, wanted by two customers queued on its row: the one queued first pays, the other gets the 409 when
     * it takes, after the early check, and it is sold once. The refused checkout leaves nothing behind.
     */
    @Test
    void twoCheckoutsOfTheLastOne_shouldSellItOnce() throws Exception {
        long restaurant = restaurant();
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                String inRound = "round " + round;
                String name = "Burger " + round;
                long burger = menuItem(restaurant, name, 1);
                long first = shopper(burger, 1);
                long second = shopper(burger, 1);
                String fullCart = cart(first);
                boolean firstQueuedFirst = round % 2 == 0;

                Future<String> firstCheckout;
                Future<String> secondCheckout;
                try (RowLockHolder row = PostgresRowLocks.holdRowLock(
                        executor, transactionManager, jdbcTemplate, "menu_items", burger)) {
                    if (firstQueuedFirst) {
                        firstCheckout = row.queue(() -> payOutcome(first));
                        secondCheckout = row.queue(() -> payOutcome(second));
                    } else {
                        secondCheckout = row.queue(() -> payOutcome(second));
                        firstCheckout = row.queue(() -> payOutcome(first));
                    }
                    row.release();
                }

                Assertions.assertEquals(firstQueuedFirst ? "PAID" : refused(name),
                        firstCheckout.get(20, TimeUnit.SECONDS), inRound);
                Assertions.assertEquals(firstQueuedFirst ? refused(name) : "PAID",
                        secondCheckout.get(20, TimeUnit.SECONDS), inRound);
                Assertions.assertEquals(0, stock(burger), inRound);
                Assertions.assertEquals(1, markedLines(burger), inRound);
                Assertions.assertEquals(1, orders(first) + orders(second), inRound);
                assertRefusedLeftNothingBehind(firstQueuedFirst ? second : first, fullCart, burger, inRound);
            }
        } finally {
            executor.shutdownNow();
        }
    }


    /**
     * X wants A (5 left) and B (1 left), Y wants B; they queue on B's row. X takes A before it waits for B (ascending
     * ids; X holds A's row while it waits), so when Y gets B first, X's 409 rolls back its take of A as well.
     */
    @Test
    void aCheckoutRefusedForItsSecondItem_shouldRollBackTheTakeOfItsFirst() throws Exception {
        long restaurant = restaurant();
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                String inRound = "round " + round;
                long a = menuItem(restaurant, "Burger " + round, 5);
                long b = menuItem(restaurant, "Shake " + round, 1);
                Assertions.assertTrue(a < b, inRound);
                long x = shopper(a, 1);
                addToCart(x, b, 1);
                long y = shopper(b, 1);
                String xCart = cart(x);
                String yCart = cart(y);
                boolean xFirst = round % 2 == 0;

                Future<String> xCheckout;
                Future<String> yCheckout;
                try (RowLockHolder row = PostgresRowLocks.holdRowLock(
                        executor, transactionManager, jdbcTemplate, "menu_items", b)) {
                    if (xFirst) {
                        xCheckout = row.queue(() -> payOutcome(x));
                        yCheckout = row.queue(() -> payOutcome(y));
                    } else {
                        yCheckout = row.queue(() -> payOutcome(y));
                        xCheckout = row.queue(() -> payOutcome(x));
                    }
                    assertRowHeldElsewhere(a, "X waits for B holding A, " + inRound);
                    row.release();
                }

                String shakeRefused = refused("Shake " + round);
                Assertions.assertEquals(xFirst ? "PAID" : shakeRefused, xCheckout.get(20, TimeUnit.SECONDS), inRound);
                Assertions.assertEquals(xFirst ? shakeRefused : "PAID", yCheckout.get(20, TimeUnit.SECONDS), inRound);
                Assertions.assertEquals(xFirst ? 4 : 5, stock(a), inRound);
                Assertions.assertEquals(0, stock(b), inRound);
                Assertions.assertEquals(xFirst ? 1 : 0, markedLines(a), inRound);
                Assertions.assertEquals(1, markedLines(b), inRound);
                Assertions.assertEquals(xFirst ? 1 : 0, orders(x), inRound);
                Assertions.assertEquals(xFirst ? 0 : 1, orders(y), inRound);
                assertRefusedLeftNothingBehind(xFirst ? y : x, xFirst ? yCart : xCart, b, inRound);
            }
        } finally {
            executor.shutdownNow();
        }
    }


    /**
     * A cart that got the shake (the higher id) first still has its burger taken first, and its order's cancel gives
     * the burger back first: with the shake's row held, each waits for it holding the burger's row already. Every
     * checkout and cancel of the two locks them in that order, so none can deadlock with another.
     */
    @Test
    void checkoutAndCancel_shouldLockTheItemsInAscendingId_whateverOrderTheCartGotThem() throws Exception {
        long restaurant = restaurant();
        long burger = menuItem(restaurant, "Burger", 5);
        long shake = menuItem(restaurant, "Shake", 5);
        Assertions.assertTrue(burger < shake, "the burger has the lower id");
        long customer = shopper(shake, 1);
        addToCart(customer, burger, 1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<String> checkout;
            try (RowLockHolder row = PostgresRowLocks.holdRowLock(
                    executor, transactionManager, jdbcTemplate, "menu_items", shake)) {
                checkout = row.queue(() -> payOutcome(customer));
                assertRowHeldElsewhere(burger, "the checkout waits for the shake holding the burger");
                row.release();
            }
            Assertions.assertEquals("PAID", checkout.get(20, TimeUnit.SECONDS));
            long orderId = orderIdOf(customer);

            Future<String> cancel;
            try (RowLockHolder row = PostgresRowLocks.holdRowLock(
                    executor, transactionManager, jdbcTemplate, "menu_items", shake)) {
                cancel = row.queue(() -> orderService.idempotentCancelOrder(customer, orderId, "cancel-" + orderId)
                        .status());
                assertRowHeldElsewhere(burger, "the cancel waits for the shake holding the burger");
                row.release();
            }
            Assertions.assertEquals("CANCELLED", cancel.get(20, TimeUnit.SECONDS));
        } finally {
            executor.shutdownNow();
        }
        Assertions.assertEquals(5, stock(burger));
        Assertions.assertEquals(5, stock(shake));
    }


    /**
     * An admin removes the limit while a checkout of the item waits for its row, queued in both orders. Removal first:
     * the take changes no row, the re-read finds no limit, and the checkout pays without a mark. Checkout first: it
     * takes and marks, and the removal makes the item unlimited, so the order's cancel gives nothing back but clears
     * the mark. Either way the item ends unlimited.
     */
    @Test
    void aLimitRemovedWhileACheckoutWaits_shouldLetItPayInBothOrders() throws Exception {
        long restaurant = restaurant();
        AuditActor admin = AuditActor.admin(adminId());
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                String inRound = "round " + round;
                long burger = menuItem(restaurant, "Burger " + round, 1);
                long customer = shopper(burger, 1);
                Callable<MenuItemStockDto> removal = () -> stockService.removeStockLimit(burger, admin);
                Callable<String> checkout = () -> payOutcome(customer);
                boolean removalFirst = round % 2 == 0;

                Future<MenuItemStockDto> removed;
                Future<String> paid;
                try (RowLockHolder row = PostgresRowLocks.holdRowLock(
                        executor, transactionManager, jdbcTemplate, "menu_items", burger)) {
                    if (removalFirst) {
                        removed = row.queue(removal);
                        paid = row.queue(checkout);
                    } else {
                        paid = row.queue(checkout);
                        removed = row.queue(removal);
                    }
                    row.release();
                }

                Assertions.assertEquals(new MenuItemStockDto(burger, null), removed.get(20, TimeUnit.SECONDS), inRound);
                Assertions.assertEquals("PAID", paid.get(20, TimeUnit.SECONDS), inRound);
                Assertions.assertNull(stock(burger), inRound);
                long orderId = orderIdOf(customer);
                Assertions.assertEquals(Map.of(burger, !removalFirst), marks(orderId), inRound);

                Assertions.assertEquals("CANCELLED",
                        orderService.idempotentCancelOrder(customer, orderId, "cancel-" + orderId).status(), inRound);
                Assertions.assertNull(stock(burger), inRound);
                Assertions.assertEquals(Map.of(burger, false), marks(orderId), inRound);
            }
        } finally {
            executor.shutdownNow();
        }
    }


    /**
     * Adding the item to a cart takes FOR KEY SHARE on its row (the cart line's foreign key), which the take's FOR NO
     * KEY UPDATE does not block: a customer fills a cart while a checkout of the item has taken its stock and not
     * committed. Were the add blocked, the pool's lock_timeout would fail it.
     */
    @Test
    void aCartAdd_shouldNotWaitForATakeThatHasNotCommitted() throws Exception {
        long burger = menuItem(restaurant(), "Burger", 5);
        long customer = signUp("stock-cart-add-" + System.nanoTime() + "@example.com");
        CountDownLatch taken = new CountDownLatch(1);
        CountDownLatch commit = new CountDownLatch(1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<Object> take = executor.submit(() -> new TransactionTemplate(transactionManager).execute(status -> {
                Assertions.assertEquals(1, menuItemRepository.takeStock(burger, 1));
                taken.countDown();
                try {
                    Assertions.assertTrue(commit.await(30, TimeUnit.SECONDS), "the take was never let commit");
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(ex);
                }
                return null;
            }));
            Assertions.assertTrue(taken.await(30, TimeUnit.SECONDS), "the take never ran");

            cartService.addMenuItemToCart(customer, burger);

            Assertions.assertFalse(take.isDone(), "the take has not committed");
            commit.countDown();
            take.get(20, TimeUnit.SECONDS);
        } finally {
            commit.countDown();
            executor.shutdownNow();
        }
        Assertions.assertEquals(4, stock(burger));
        Assertions.assertEquals("4.50 USD [" + burger + "x1]", cart(customer));
    }


    /**
     * Order O took one of two, and customer Z wants one: O's cancel and Z's checkout queue on the row in both orders.
     * Z pays either way and one is left, neither given back nor taken twice.
     */
    @Test
    void aCheckoutRacingACancel_shouldLeaveTheCancelledOneForSale() throws Exception {
        long restaurant = restaurant();
        ExecutorService executor = Executors.newFixedThreadPool(3);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                String inRound = "round " + round;
                long burger = menuItem(restaurant, "Burger " + round, 2);
                long owner = shopper(burger, 1);
                OrderDto o = cartService.checkoutWithIdempotency(owner, "PAID", UUID.randomUUID().toString());
                Assertions.assertEquals(1, stock(burger), inRound);
                long z = shopper(burger, 1);
                Callable<String> cancelCommand =
                        () -> orderService.idempotentCancelOrder(owner, o.id(), "cancel-" + o.id()).status();
                Callable<String> checkoutCommand = () -> payOutcome(z);
                boolean cancelFirst = round % 2 == 0;

                Future<String> cancelled;
                Future<String> paid;
                try (RowLockHolder row = PostgresRowLocks.holdRowLock(
                        executor, transactionManager, jdbcTemplate, "menu_items", burger)) {
                    if (cancelFirst) {
                        cancelled = row.queue(cancelCommand);
                        paid = row.queue(checkoutCommand);
                    } else {
                        paid = row.queue(checkoutCommand);
                        cancelled = row.queue(cancelCommand);
                    }
                    row.release();
                }

                Assertions.assertEquals("CANCELLED", cancelled.get(20, TimeUnit.SECONDS), inRound);
                Assertions.assertEquals("PAID", paid.get(20, TimeUnit.SECONDS), inRound);
                Assertions.assertEquals(1, stock(burger), inRound);
                Assertions.assertEquals(Map.of(burger, false), marks(o.id()), inRound);
                Assertions.assertEquals(1, markedLines(burger), inRound);
            }
        } finally {
            executor.shutdownNow();
        }
    }


    /**
     * Twenty checkouts of an item with seven left, let go at once: exactly seven pay and thirteen get the 409, from the
     * early check or from the take, and nothing else happens (no lock timeout, no oversell).
     */
    @Test
    void aStormOfCheckouts_shouldSellExactlyWhatIsLeft() throws Exception {
        long burger = menuItem(restaurant(), "Burger", 7);
        List<Long> shoppers = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            shoppers.add(shopper(burger, 1));
        }
        // Twenty connections at once, below the pool's thirty.
        ExecutorService executor = Executors.newFixedThreadPool(shoppers.size());
        try {
            CountDownLatch ready = new CountDownLatch(shoppers.size());
            CountDownLatch start = new CountDownLatch(1);
            List<Future<String>> checkouts = new ArrayList<>();
            for (long shopper : shoppers) {
                checkouts.add(executor.submit(() -> {
                    ready.countDown();
                    Assertions.assertTrue(start.await(30, TimeUnit.SECONDS), "never started");
                    return payOutcome(shopper);
                }));
            }
            Assertions.assertTrue(ready.await(30, TimeUnit.SECONDS), "the checkouts never got their threads");
            start.countDown();

            Map<String, Integer> outcomes = new HashMap<>();
            for (Future<String> checkout : checkouts) {
                outcomes.merge(checkout.get(60, TimeUnit.SECONDS), 1, Integer::sum);
            }
            Assertions.assertEquals(Map.of("PAID", 7, refused("Burger"), 13), outcomes);
            Assertions.assertEquals(0, stock(burger));
            Assertions.assertEquals(7, markedLines(burger));
        } finally {
            executor.shutdownNow();
        }
    }


    /**
     * The lock timeout (55P03) in a Kafka listener, here the order-delivery listener's pickup record
     * (delivery.picked_up) behind a held order row: a transient database failure, which the listeners retry for
     * minutes (KafkaListenerConfig) instead of dead-lettering the event after their three quick retries. The checkout's
     * 503 for it is a case of AbstractStockIntegrationTests, on both databases.
     */
    @Test
    void aLockTimeoutInAKafkaListener_shouldBeATransientFailure() throws Exception {
        long customer = signUp("stock-lock-timeout-" + System.nanoTime() + "@example.com");
        OrderDto paid = order(customer, "PAID", menuItem(restaurant(), "Burger", 5), 1);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try (RowLockHolder row = PostgresRowLocks.holdRowLock(
                executor, transactionManager, jdbcTemplate, "orders", paid.id())) {
            CannotAcquireLockException timedOut = Assertions.assertThrows(CannotAcquireLockException.class,
                    () -> orderLifecycleCommands.recordPickup(paid.id(), LocalDateTime.now(), OrderActor.system()));
            SQLException cause = Assertions.assertInstanceOf(SQLException.class, timedOut.getMostSpecificCause());
            Assertions.assertEquals("55P03", cause.getSQLState());
            // Wrapped as DeliveryCompletionConsumer and the listener container wrap it.
            Assertions.assertTrue(KafkaListenerConfig.isTransientDatabaseFailure(new ListenerExecutionFailedException(
                    "Listener method threw exception",
                    new IllegalStateException("Unable to process delivery event for the order", timedOut)
            )));
            row.release();
        } finally {
            executor.shutdownNow();
        }
    }


    /**
     * The same lock timeout in a signup and in the update every login makes, behind the SHARE lock that V16's
     * CREATE INDEX holds on customers (reads pass, writes wait). The signup's inserts run through
     * JdbcUserDetailsManager and the login's update in the security filter chain, which ApiExceptionHandler does not
     * reach, yet each gets the 503. A right and a wrong password get the same answer and leave the client's session
     * as it was: none is created, and a signed-in one is neither replaced nor dropped (in production any of that
     * would show in a Set-Cookie header and tell the right password apart). Nothing is left behind: no account and
     * no failed attempt.
     */
    @Test
    void aSignupOrALoginWaitingLongerThanTheLockTimeout_shouldGet503WithRetryAfter() throws Exception {
        String member = "stock-login-lock-timeout-" + System.nanoTime() + "@example.com";
        signUp(member);
        MockHttpSession signedIn = login(member, "demo123");
        String newcomer = "stock-signup-lock-timeout-" + System.nanoTime() + "@example.com";
        String signup = "{\"email\": \"" + newcomer + "\", \"password\": \"demo123\"}";
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("LOCK TABLE customers IN SHARE MODE");
                assertDatabaseBusy(mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signup)));
                for (String password : List.of("demo123", "wrong")) {
                    ResultActions login = mockMvc.perform(post("/login")
                            .param("username", member)
                            .param("password", password));
                    assertDatabaseBusy(login);
                    Assertions.assertNull(login.andReturn().getRequest().getSession(false),
                            "a login answered 503 must not create a session (password " + password + ")");
                    assertDatabaseBusy(mockMvc.perform(post("/login")
                            .session(signedIn)
                            .param("username", member)
                            .param("password", password)));
                    Assertions.assertFalse(signedIn.isInvalid(),
                            "a login answered 503 must leave the session it came with (password " + password + ")");
                }
            } finally {
                holder.rollback();
            }
        }

        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM customers WHERE email = ?", Integer.class, newcomer));
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT failed_login_attempts FROM customers WHERE email = ?", Integer.class, member));
        mockMvc.perform(get("/me").session(signedIn)).andExpect(status().isOk());
        mockMvc.perform(post("/signup").contentType(MediaType.APPLICATION_JSON).content(signup))
                .andExpect(status().isCreated());
        login(member, "demo123");
    }


    /**
     * A locked and a disabled account get that same 503, a right and a wrong password alike: their failed login makes
     * the update any failed login makes, which waits out lock_timeout too. A 401 at once would tell them from every
     * other account. Nothing is left behind, and outside the window the locked account answers 401 at once and keeps
     * its count and its lock: a failed attempt neither extends nor resets it.
     */
    @Test
    void aLockedOrDisabledLoginWaitingLongerThanTheLockTimeout_shouldGetTheSame503() throws Exception {
        String locked = "stock-locked-lock-timeout-" + System.nanoTime() + "@example.com";
        String disabled = "stock-disabled-lock-timeout-" + System.nanoTime() + "@example.com";
        signUp(locked);
        signUp(disabled);
        for (int attempt = 0; attempt < 5; attempt++) {
            mockMvc.perform(post("/login").param("username", locked).param("password", "wrong"))
                    .andExpect(status().isUnauthorized());
        }
        jdbcTemplate.update("UPDATE customers SET enabled = FALSE WHERE email = ?", disabled);
        Map<String, Object> lockout = failedAttemptsAndLock(locked);
        Assertions.assertEquals(5, ((Number) lockout.get("failed_login_attempts")).intValue());
        Assertions.assertNotNull(lockout.get("locked_until"));
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("LOCK TABLE customers IN SHARE MODE");
                for (String account : List.of(locked, disabled)) {
                    for (String password : List.of("demo123", "wrong")) {
                        ResultActions login = mockMvc.perform(post("/login")
                                .param("username", account)
                                .param("password", password));
                        assertDatabaseBusy(login);
                        Assertions.assertNull(login.andReturn().getRequest().getSession(false),
                                "a login answered 503 must not create a session (" + account + ", " + password + ")");
                    }
                }
            } finally {
                holder.rollback();
            }
        }

        Assertions.assertEquals(lockout, failedAttemptsAndLock(locked));
        Assertions.assertEquals(0, ((Number) failedAttemptsAndLock(disabled).get("failed_login_attempts")).intValue());
        mockMvc.perform(post("/login").param("username", locked).param("password", "wrong"))
                .andExpect(status().isUnauthorized());
        Assertions.assertEquals(lockout, failedAttemptsAndLock(locked));
    }


    /**
     * A login whose account lookup itself waits out lock_timeout never checked the password: it gets the same 503 and
     * counts no failed attempt. The lock is on authorities only, which the lookup reads second, so the update that
     * would count a failed attempt (on customers) would get through: a 401 or a counted attempt would show here.
     */
    @Test
    void aLoginWhoseLookupWaitsLongerThanTheLockTimeout_shouldGet503AndCountNothing() throws Exception {
        String member = "stock-lookup-lock-timeout-" + System.nanoTime() + "@example.com";
        signUp(member);
        try (Connection holder = dataSource.getConnection()) {
            holder.setAutoCommit(false);
            try (Statement statement = holder.createStatement()) {
                statement.execute("LOCK TABLE authorities IN ACCESS EXCLUSIVE MODE");
                for (String password : List.of("demo123", "wrong")) {
                    ResultActions login = mockMvc.perform(post("/login")
                            .param("username", member)
                            .param("password", password));
                    assertDatabaseBusy(login);
                    Assertions.assertNull(login.andReturn().getRequest().getSession(false),
                            "a login answered 503 must not create a session (password " + password + ")");
                }
            } finally {
                holder.rollback();
            }
        }

        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT failed_login_attempts FROM customers WHERE email = ?", Integer.class, member));
        login(member, "demo123");
    }


    // ---- helpers ----


    /**
     * The 503 of a statement that waited longer than lock_timeout, with its Retry-After.
     */
    private static void assertDatabaseBusy(ResultActions result) throws Exception {
        result.andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("Service temporarily unavailable, please retry"));
    }


    private Map<String, Object> failedAttemptsAndLock(String email) {
        return jdbcTemplate.queryForMap(
                "SELECT failed_login_attempts, locked_until FROM customers WHERE email = ?", email);
    }


    /**
     * A new customer with {@code quantity} of the item in the cart, filled before any row is held.
     */
    private long shopper(long menuItemId, int quantity) {
        long customerId = signUp("stock-race-" + System.nanoTime() + "@example.com");
        addToCart(customerId, menuItemId, quantity);
        return customerId;
    }


    /**
     * The customer's POST /payments/checkout through the service: the order's status, or the code and message of the
     * 409.
     */
    private String payOutcome(long customerId) {
        try {
            return paymentService.payAndCheckout(customerId, "pay-" + customerId, CARD_BODY).status();
        } catch (ConflictException ex) {
            return "CONFLICT|" + ex.getCode() + "|" + ex.getMessage();
        }
    }


    private int markedLines(long menuItemId) {
        return jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_history_items WHERE menu_item_id = ? AND stock_reserved = TRUE",
                Integer.class, menuItemId);
    }


    private long orderIdOf(long customerId) {
        return jdbcTemplate.queryForObject("SELECT id FROM orders WHERE customer_id = ?", Long.class, customerId);
    }


    /**
     * Another transaction holds the item's row: a NOWAIT lock of it is refused at once (55P03, lock_not_available).
     */
    private void assertRowHeldElsewhere(long menuItemId, String message) {
        DataAccessException refused = Assertions.assertThrows(DataAccessException.class, () -> jdbcTemplate.queryForObject(
                "SELECT id FROM menu_items WHERE id = ? FOR UPDATE NOWAIT", Long.class, menuItemId), message);
        SQLException cause = Assertions.assertInstanceOf(SQLException.class, refused.getMostSpecificCause(), message);
        Assertions.assertEquals("55P03", cause.getSQLState(), message);
    }


    /**
     * The customer's checkout was refused when it took the stock, after the order, its event and the emptied cart were
     * written: its cart is as it was and no idempotency record is left, so with one more in stock the retry with the
     * same key pays.
     */
    private void assertRefusedLeftNothingBehind(long customerId, String fullCart, long shortItem, String inRound) {
        Assertions.assertEquals(fullCart, cart(customerId), inRound);
        Assertions.assertEquals(0, idempotencyRecords(customerId, "pay-" + customerId), inRound);
        limit(shortItem, 1);
        Assertions.assertEquals("PAID", payOutcome(customerId), inRound);
    }


    private static String refused(String menuItemName) {
        return "CONFLICT|" + StockService.OUT_OF_STOCK + "|" + outOfStock(menuItemName);
    }
}
