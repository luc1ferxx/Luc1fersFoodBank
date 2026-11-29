package io.github.luc1ferxx.foodbank.fulfilment;


import io.github.luc1ferxx.foodbank.money.Money;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;


import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import java.util.Map;


/**
 * The timeout paths end to end on PostgreSQL, Redis and Kafka: pay at a staffed restaurant -> no accept ->
 * auto-cancelled (MERCHANT_TIMEOUT); pay at a restaurant without a merchant account -> never auto-cancelled; and an
 * admin's unpaid order cancelled by the payment timeout. Own class (and containers) because its timeouts are short;
 * the happy paths in {@link FulfilmentFlowContainerTests} run with a long accept timeout.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers(disabledWithoutDocker = true)
class FulfilmentTimeoutContainerTests extends FulfilmentContainerTestSupport {

    private static final Duration TIMEOUT = Duration.ofSeconds(8);

    @Container
    static PostgreSQLContainer POSTGRES = postgres();

    @Container
    static GenericContainer<?> REDIS = redis();

    @Container
    static KafkaContainer KAFKA = kafka();


    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registerInfrastructure(registry, POSTGRES, REDIS, KAFKA);
        // app.fulfilment.accept-timeout-enabled is left at its default (on).
        registry.add("app.fulfilment.accept-timeout", () -> TIMEOUT.toSeconds() + "s");
        registry.add("app.fulfilment.payment-timeout", () -> TIMEOUT.toSeconds() + "s");
        registry.add("app.fulfilment.deadline-poller.interval", () -> "250ms");
    }


    @Test
    void ordersNobodyActsOn_shouldBeCancelledByTheAcceptAndPaymentTimeouts() {
        String customer = signUpAndLogin();
        String fashionWok = login("merchant.fashionwok@example.com", "merchant123");
        String admin = login("demo@example.com", "demo123");

        Long paidOrderId = payForItemOf(customer, "Fashion Wok", "e2e-timeout-" + System.nanoTime());
        String otherCustomer = signUpAndLogin();
        Long unstaffedOrderId = payForItemOf(otherCustomer, newRestaurantWithoutStaff(), "e2e-unstaffed-" + System.nanoTime());
        // Only an admin can place an unpaid order.
        addToCart(admin, menuItemOf("SGD Tofu House"));
        HttpHeaders checkoutHeaders = headers(admin);
        checkoutHeaders.set("Idempotency-Key", "e2e-placed-" + System.nanoTime());
        EntityExchangeResult<Map> placed = restTestClient.post()
                .uri(url("/cart/checkout"))
                .headers(requestHeaders -> requestHeaders.addAll(checkoutHeaders))
                .exchange()
                .returnResult(Map.class);
        Assertions.assertEquals("PLACED", placed.getResponseBody().get("status"));
        Long placedOrderId = ((Number) placed.getResponseBody().get("id")).longValue();

        // Present in the inbox, whatever its status by then.
        await("the paid order to reach the Fashion Wok inbox", EVENT_WAIT, () ->
                findById(getList("/merchant/orders", fashionWok), "order_id", paidOrderId) != null);

        Duration timeoutWait = TIMEOUT.plus(EVENT_WAIT);
        await("the accept timeout to cancel the paid order", timeoutWait, () ->
                "CANCELLED".equals(orderOf(customer, paidOrderId).get("status")));
        Assertions.assertEquals("MERCHANT_TIMEOUT", orderOf(customer, paidOrderId).get("cancel_reason"));
        await("the payment timeout to cancel the placed order", timeoutWait, () ->
                "CANCELLED".equals(orderOf(admin, placedOrderId).get("status")));
        Assertions.assertEquals("PAYMENT_TIMEOUT", orderOf(admin, placedOrderId).get("cancel_reason"));

        Map<?, ?> notification = awaitValue("the timeout notification", EVENT_WAIT, () -> {
            Map<?, ?> cancelled = notificationOf(customer, paidOrderId, "order.cancelled");
            return cancelled != null && "Order cancelled: the restaurant did not respond".equals(cancelled.get("title"))
                    ? cancelled
                    : null;
        });
        // ADR 0002 D12: the timeout opened the refund of the captured payment, which the notification promises, and
        // the after-sales poller (on wherever Kafka is) executes it through the simulated gateway.
        Assertions.assertTrue(
                String.valueOf(notification.get("message")).endsWith("Your payment will be refunded automatically."),
                () -> String.valueOf(notification.get("message"))
        );
        await("the after-sales poller to refund the cancelled order", EVENT_WAIT, () ->
                List.of("ORDER_CANCELLED|REFUNDED|SUCCEEDED").equals(jdbcTemplate.query("""
                        SELECT after_sales_cases.kind, after_sales_cases.status, refunds.status AS refund_status
                        FROM after_sales_cases
                        JOIN refunds ON refunds.case_id = after_sales_cases.id
                        WHERE after_sales_cases.order_id = ?
                        """,
                        (row, index) -> row.getString("kind") + "|" + row.getString("status") + "|"
                                + row.getString("refund_status"),
                        paidOrderId
                )));
        // ADR 0002 P3-10: the after-sales notification group tells the customer the refund went through, in the
        // order's currency and under its public number. The case's opening sent nothing (the cancellation notice
        // already promised the refund), and it came before the refund on the order's partition.
        Map<?, ?> refunded = awaitValue("the refund notification", EVENT_WAIT, () ->
                notificationOf(customer, paidOrderId, "aftersales.case_refunded"));
        Map<String, Object> paid = jdbcTemplate.queryForMap(
                "SELECT total_price, currency, order_no FROM orders WHERE id = ?", paidOrderId);
        Assertions.assertEquals("Refund completed", refunded.get("title"));
        Assertions.assertEquals("Your payment of "
                        + Money.of((BigDecimal) paid.get("total_price"), String.valueOf(paid.get("currency")))
                        + " for cancelled order #" + paid.get("order_no") + " was refunded.",
                refunded.get("message"));
        Assertions.assertNull(notificationOf(customer, paidOrderId, "aftersales.case_opened"));
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM after_sales_cases WHERE order_id = ?", Integer.class, placedOrderId),
                "the payment timeout cancelled an unpaid order");
        await("the merchant inbox to show the cancelled order", EVENT_WAIT, () ->
                "CANCELLED".equals(inboxStatus(fashionWok, paidOrderId)));
        EntityExchangeResult<Map> lateAccept = post("/merchant/orders/" + paidOrderId + "/accept", fashionWok);
        Assertions.assertEquals(HttpStatus.CONFLICT, lateAccept.getStatus());
        Assertions.assertEquals("ORDER_STATUS_CONFLICT", lateAccept.getResponseBody().get("code"));
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM deliveries WHERE order_id IN (?, ?)", Integer.class, paidOrderId, placedOrderId));
        Assertions.assertTrue(metricCount("onlineorder.fulfilment.merchant.decisions", "decision:timeout", admin) >= 1);

        // The restaurant without a merchant account: the inbox and the timeout group both handled its order.paid long
        // before the staffed order timed out, yet it has no deadline and stays PAID.
        await("the unstaffed order to reach its inbox", EVENT_WAIT, () -> jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM merchant_orders WHERE order_id = ?", Integer.class, unstaffedOrderId) == 1);
        await("the timeout group to handle the unstaffed order.paid", EVENT_WAIT, () -> jdbcTemplate.queryForObject("""
                SELECT COUNT(*)
                FROM processed_events
                WHERE consumer_name = 'order-timeout-consumer'
                  AND aggregate_id = ?
                  AND event_type = 'order.paid'
                """, Integer.class, unstaffedOrderId) == 1);
        Assertions.assertEquals("PAID", orderOf(otherCustomer, unstaffedOrderId).get("status"));
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_deadlines WHERE order_id = ?", Integer.class, unstaffedOrderId));
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_type = 'MERCHANT_ORDER' AND aggregate_id = ?",
                Integer.class,
                unstaffedOrderId
        ));
        Assertions.assertTrue(metricCount("onlineorder.fulfilment.merchant.orders_received", "staffing:unstaffed", admin) >= 1);
        Assertions.assertTrue(metricCount("onlineorder.fulfilment.merchant.orders_received", "staffing:staffed", admin) >= 1);
    }


    private String newRestaurantWithoutStaff() {
        String name = "Unstaffed Kitchen " + System.nanoTime();
        jdbcTemplate.update("INSERT INTO restaurants (name, address, phone) VALUES (?, '1 Test St', '(408) 555-0000')", name);
        Long restaurantId = jdbcTemplate.queryForObject("SELECT id FROM restaurants WHERE name = ?", Long.class, name);
        jdbcTemplate.update(
                "INSERT INTO menu_items (restaurant_id, name, price, description) VALUES (?, 'House Noodles', 9.50, 'Test')",
                restaurantId
        );
        return name;
    }
}
