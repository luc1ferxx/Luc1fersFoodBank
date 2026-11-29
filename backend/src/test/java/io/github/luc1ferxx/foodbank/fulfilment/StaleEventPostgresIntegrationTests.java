package io.github.luc1ferxx.foodbank.fulfilment;


import io.github.luc1ferxx.foodbank.aftersales.AfterSalesCustomerService;
import io.github.luc1ferxx.foodbank.aftersales.OpenAfterSalesBody;
import io.github.luc1ferxx.foodbank.fulfilment.dispatch.DispatchService;
import io.github.luc1ferxx.foodbank.fulfilment.merchant.MerchantAfterSalesInboxService;
import io.github.luc1ferxx.foodbank.fulfilment.merchant.MerchantAfterSalesService;
import io.github.luc1ferxx.foodbank.fulfilment.merchant.MerchantInboxService;
import io.github.luc1ferxx.foodbank.fulfilment.notification.DeliveryNotificationService;
import io.github.luc1ferxx.foodbank.fulfilment.order.OrderLifecycleCommands;
import io.github.luc1ferxx.foodbank.fulfilment.timeout.OrderDeadlineService;
import io.github.luc1ferxx.foodbank.messaging.AfterSalesEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.DeliveryEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.DeliveryEventPayload;
import io.github.luc1ferxx.foodbank.messaging.OrderEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.contract.EventContracts;
import io.github.luc1ferxx.foodbank.messaging.contract.EventTopic;
import io.github.luc1ferxx.foodbank.model.OrderActor;
import io.github.luc1ferxx.foodbank.model.OrderStatus;
import io.github.luc1ferxx.foodbank.service.CartService;
import io.github.luc1ferxx.foodbank.service.CustomerService;
import io.github.luc1ferxx.foodbank.service.EventSequenceTracker;
import io.github.luc1ferxx.foodbank.service.OrderEventHandlerService;
import io.github.luc1ferxx.foodbank.service.OrderService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;


import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;


import static io.github.luc1ferxx.foodbank.fulfilment.FulfilmentTestEvents.orderEvent;
import static io.github.luc1ferxx.foodbank.fulfilment.FulfilmentTestEvents.withOrderNo;


/**
 * Consumers that keep per-aggregate state skip an event whose sequence is not above the last one they applied for the
 * order (a dead letter replayed after later events), on real PostgreSQL. The out-of-order rules they had before
 * sequences still hold: a late order.paid still records the payment, and event types a consumer ignores do not move its
 * position, so a replayed order.accepted after order.preparing still gets a rider. The merchant's after-sales inbox
 * does the same per after-sales case.
 */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=" +
                "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration"
})
@Testcontainers(disabledWithoutDocker = true)
class StaleEventPostgresIntegrationTests {

    private static final long BURGER_KING = 1L;

    private static final String MERCHANT_AFTER_SALES_CONSUMER = "merchant-aftersales-consumer";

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


    private static final AtomicLong ORDER_IDS = new AtomicLong(900_000L);

    @Autowired
    private EventSequenceTracker tracker;

    @Autowired
    private OrderDeadlineService orderDeadlineService;

    @Autowired
    private DispatchService dispatchService;

    @Autowired
    private MerchantInboxService merchantInboxService;

    @Autowired
    private MerchantAfterSalesInboxService merchantAfterSalesInboxService;

    @Autowired
    private MerchantAfterSalesService merchantAfterSalesService;

    @Autowired
    private AfterSalesCustomerService afterSalesCustomerService;

    @Autowired
    private OrderEventHandlerService orderEventHandlerService;

    @Autowired
    private DeliveryNotificationService deliveryNotificationService;

    @Autowired
    private CustomerService customerService;

    @Autowired
    private CartService cartService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private EventContracts eventContracts;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private MeterRegistry meterRegistry;

    @Autowired
    private PlatformTransactionManager transactionManager;


    @Test
    void tracker_shouldApplyNewerEventsAndSkipOlderOnesPerConsumer() {
        long orderId = ORDER_IDS.incrementAndGet();
        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
        double skippedBefore = staleSkipped("tracker-test");

        List<Boolean> applied = transaction.execute(status -> List.of(
                tracker.advance("tracker-test", orderEvent("order.paid", orderId, BURGER_KING, "PAID", 2)),
                tracker.advance("tracker-test", orderEvent("order.accepted", orderId, BURGER_KING, "ACCEPTED", 3)),
                // A copy of an applied event, and an event older than the last applied one.
                tracker.advance("tracker-test", orderEvent("order.accepted", orderId, BURGER_KING, "ACCEPTED", 3)),
                tracker.advance("tracker-test", orderEvent("order.created", orderId, BURGER_KING, "PLACED", 1)),
                // Another consumer keeps its own position.
                tracker.advance("other-test", orderEvent("order.created", orderId, BURGER_KING, "PLACED", 1)),
                // An event written before sequences existed is always applied and moves nothing.
                tracker.advance("tracker-test", orderEvent("order.created", orderId, BURGER_KING, "PLACED"))
        ));

        Assertions.assertEquals(List.of(true, true, false, false, true, true), applied);
        Assertions.assertEquals(3L, position("tracker-test", orderId));
        Assertions.assertEquals(1L, position("other-test", orderId));
        Assertions.assertEquals(skippedBefore + 2, staleSkipped("tracker-test"));
    }


    @Test
    void timeout_aLateOrderCreated_shouldNotSetAPaymentDeadlineForAnOrderThatWasPaid() {
        long orderId = ORDER_IDS.incrementAndGet();

        orderDeadlineService.handle(orderEvent("order.created", orderId, BURGER_KING, "PLACED", 1));
        Assertions.assertEquals(List.of("PAYMENT"), deadlines(orderId));
        orderDeadlineService.handle(orderEvent("order.paid", orderId, BURGER_KING, "PAID", 2));
        Assertions.assertEquals(List.of(), deadlines(orderId));

        // A copy of order.created (a new event id, so processed_events does not catch it) replayed from the DLT.
        orderDeadlineService.handle(orderEvent("order.created", orderId, BURGER_KING, "PLACED", 1));

        Assertions.assertEquals(List.of(), deadlines(orderId), "the stale order.created set no deadline");
        Assertions.assertEquals(2L, position("order-timeout-consumer", orderId));
    }


    @Test
    void dispatch_shouldIgnoreOtherEventTypesForItsPositionAndSkipAnAcceptedOlderThanTheCancel() {
        long orderId = ORDER_IDS.incrementAndGet();

        // order.accepted (3) was dead-lettered for want of a rider; order.preparing (4) is not a dispatch event.
        dispatchService.handle(orderEvent("order.preparing", orderId, BURGER_KING, "PREPARING", 4));
        Assertions.assertNull(position("dispatch-consumer", orderId));
        // The operator replays the dead letter: it still gets a rider.
        dispatchService.handle(orderEvent("order.accepted", orderId, BURGER_KING, "ACCEPTED", 3));
        Assertions.assertEquals(List.of("ASSIGNED"), deliveries(orderId));

        dispatchService.handle(orderEvent("order.cancelled", orderId, BURGER_KING, "CANCELLED", 5));
        double skippedBefore = staleSkipped("dispatch-consumer");
        dispatchService.handle(orderEvent("order.accepted", orderId, BURGER_KING, "ACCEPTED", 3));

        Assertions.assertEquals(List.of("CANCELLED"), deliveries(orderId));
        Assertions.assertEquals(5L, position("dispatch-consumer", orderId));
        Assertions.assertEquals(skippedBefore + 1, staleSkipped("dispatch-consumer"));
    }


    @Test
    void merchantInbox_staleEventsShouldNotMoveTheStatusButALateOrderPaidStillRecordsThePayment() {
        long orderId = ORDER_IDS.incrementAndGet();

        // order.paid (1) and order.accepted (2) were dead-lettered from the merchant group; order.cancelled (3) arrives.
        merchantInboxService.handle(orderEvent("order.cancelled", orderId, BURGER_KING, "CANCELLED", 3));
        Assertions.assertEquals("CANCELLED", inboxStatus(orderId));
        Assertions.assertNull(paidAt(orderId), "a tombstone the merchant does not see");

        merchantInboxService.handle(orderEvent("order.accepted", orderId, BURGER_KING, "ACCEPTED", 2));
        merchantInboxService.handle(orderEvent("order.paid", orderId, BURGER_KING, "PAID", 1));

        Assertions.assertEquals("CANCELLED", inboxStatus(orderId));
        Assertions.assertNotNull(paidAt(orderId), "the late order.paid still recorded the payment");
        Assertions.assertEquals(3L, position("merchant-inbox-consumer", orderId));
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_type = 'MERCHANT_ORDER' AND aggregate_id = ?",
                Integer.class, orderId), "a stale order.paid announces nothing");
    }


    @Test
    void merchantInbox_inOrderEvents_shouldStillMoveTheRowForward() {
        long orderId = ORDER_IDS.incrementAndGet();
        OrderEventEnvelope paid = orderEvent("order.paid", orderId, BURGER_KING, "PAID", 1);

        merchantInboxService.handle(paid);
        merchantInboxService.handle(orderEvent("order.accepted", orderId, BURGER_KING, "ACCEPTED", 2));
        merchantInboxService.handle(orderEvent("order.preparing", orderId, BURGER_KING, "PREPARING", 3));

        Assertions.assertEquals("PREPARING", inboxStatus(orderId));
        Assertions.assertEquals(3L, position("merchant-inbox-consumer", orderId));
        // Burger King has active demo merchants, so the paid order was announced through the outbox with sequence 1.
        Assertions.assertEquals(1L, jdbcTemplate.queryForObject("""
                SELECT aggregate_sequence FROM outbox_events
                WHERE aggregate_type = 'MERCHANT_ORDER' AND aggregate_id = ?
                """, Long.class, orderId));
    }


    /**
     * Order events version 2 carry the order's public number (V14). A version 1 event leaves the inbox row without one;
     * any later event that carries it fills it, a stale one included (the number never changes), and none replaces it.
     */
    @Test
    void merchantInbox_aMissingOrderNumber_shouldBeFilledByAnyEventThatCarriesItButNeverReplaced() {
        long orderId = ORDER_IDS.incrementAndGet();
        long orderNo = orderNo(orderId);

        // order.cancelled (3) arrives first, as a version 1 event: a tombstone without a number.
        merchantInboxService.handle(orderEvent("order.cancelled", orderId, BURGER_KING, "CANCELLED", 3));
        Assertions.assertNull(inboxOrderNo(orderId));

        // The dead-lettered order.accepted (2), replayed as a version 2 event: stale, but it brings the number.
        merchantInboxService.handle(
                withOrderNo(orderEvent("order.accepted", orderId, BURGER_KING, "ACCEPTED", 2), orderNo));
        Assertions.assertEquals(orderNo, inboxOrderNo(orderId));
        Assertions.assertEquals("CANCELLED", inboxStatus(orderId));

        // Events with another number (no real order has two), a stale one and a later one, leave the stored number.
        merchantInboxService.handle(
                withOrderNo(orderEvent("order.paid", orderId, BURGER_KING, "PAID", 1), orderNo + 1));
        merchantInboxService.handle(
                withOrderNo(orderEvent("order.completed", orderId, BURGER_KING, "COMPLETED", 4), orderNo + 1));
        Assertions.assertEquals(orderNo, inboxOrderNo(orderId));
        Assertions.assertEquals("CANCELLED", inboxStatus(orderId));
        Assertions.assertNotNull(paidAt(orderId), "the late order.paid still recorded the payment");
        Assertions.assertEquals(4L, position("merchant-inbox-consumer", orderId));
    }


    @Test
    void merchantInbox_aVersion2OrderPaid_shouldCreateTheRowWithTheNumberAndAVersion1OneWithout() {
        long numbered = ORDER_IDS.incrementAndGet();
        long unnumbered = ORDER_IDS.incrementAndGet();

        merchantInboxService.handle(
                withOrderNo(orderEvent("order.paid", numbered, BURGER_KING, "PAID", 1), orderNo(numbered)));
        merchantInboxService.handle(orderEvent("order.paid", unnumbered, BURGER_KING, "PAID", 1));
        // A later version 1 event has no number to give.
        merchantInboxService.handle(orderEvent("order.accepted", unnumbered, BURGER_KING, "ACCEPTED", 2));

        Assertions.assertEquals(orderNo(numbered), inboxOrderNo(numbered));
        Assertions.assertNull(inboxOrderNo(unnumbered));
        Assertions.assertEquals("ACCEPTED", inboxStatus(unnumbered));
    }


    /**
     * ADR 0002 section 27, follow-up 13: an order event replayed from the dead letters after a later event of its order
     * was notified would tell the customer about a step the order has left. It writes nothing and counts as skipped;
     * the next event still notifies.
     */
    @Test
    void orderNotifications_anEventReplayedAfterALaterOne_shouldNotNotify() {
        PaidOrder order = paidBurgerKingOrder();
        // order.paid (2) was dead-lettered from the notification group; order.accepted (3) got through.
        orderEventHandlerService.handle(customerOrderEvent(order, "order.accepted", "ACCEPTED", 3));
        double skippedBefore = staleSkipped("order-notification-consumer");

        orderEventHandlerService.handle(customerOrderEvent(order, "order.paid", "PAID", 2));

        Assertions.assertEquals(List.of("order.accepted"), notifications(order.id()));
        Assertions.assertEquals(3L, position("order-notification-consumer", order.id()));
        Assertions.assertEquals(skippedBefore + 1, staleSkipped("order-notification-consumer"));
        orderEventHandlerService.handle(customerOrderEvent(order, "order.preparing", "PREPARING", 4));
        Assertions.assertEquals(List.of("order.accepted", "order.preparing"), notifications(order.id()));
    }


    /**
     * The delivery takes the number from the order.accepted that creates it; one created from a version 1 event gets it
     * from the next order.accepted or order.cancelled that carries it, stale or not, and keeps the first it got.
     */
    @Test
    void dispatch_aMissingOrderNumber_shouldBeFilledByAnEventThatCarriesItButNeverReplaced() {
        long staleFilled = ORDER_IDS.incrementAndGet();
        long cancelFilled = ORDER_IDS.incrementAndGet();
        long numbered = ORDER_IDS.incrementAndGet();

        // A version 1 order.accepted (3) assigns a rider; the delivery has no number.
        dispatchService.handle(orderEvent("order.accepted", staleFilled, BURGER_KING, "ACCEPTED", 3));
        Assertions.assertEquals(List.of("ASSIGNED"), deliveries(staleFilled));
        Assertions.assertNull(deliveryOrderNo(staleFilled));
        // A version 2 copy with an older sequence is stale: no second rider, but the number.
        dispatchService.handle(withOrderNo(
                orderEvent("order.accepted", staleFilled, BURGER_KING, "ACCEPTED", 2), orderNo(staleFilled)));
        Assertions.assertEquals(orderNo(staleFilled), deliveryOrderNo(staleFilled));
        Assertions.assertEquals(List.of("ASSIGNED"), deliveries(staleFilled));
        // order.cancelled (5) with another number cancels the delivery and keeps the stored number.
        dispatchService.handle(withOrderNo(
                orderEvent("order.cancelled", staleFilled, BURGER_KING, "CANCELLED", 5), orderNo(staleFilled) + 1));
        Assertions.assertEquals(List.of("CANCELLED"), deliveries(staleFilled));
        Assertions.assertEquals(orderNo(staleFilled), deliveryOrderNo(staleFilled));

        // A version 2 order.cancelled fills the number of a delivery a version 1 order.accepted created.
        dispatchService.handle(orderEvent("order.accepted", cancelFilled, BURGER_KING, "ACCEPTED", 3));
        dispatchService.handle(withOrderNo(
                orderEvent("order.cancelled", cancelFilled, BURGER_KING, "CANCELLED", 5), orderNo(cancelFilled)));
        Assertions.assertEquals(List.of("CANCELLED"), deliveries(cancelFilled));
        Assertions.assertEquals(orderNo(cancelFilled), deliveryOrderNo(cancelFilled));

        // A version 2 order.accepted creates the delivery with its number; a version 1 cancel takes nothing away.
        dispatchService.handle(
                withOrderNo(orderEvent("order.accepted", numbered, BURGER_KING, "ACCEPTED", 3), orderNo(numbered)));
        Assertions.assertEquals(orderNo(numbered), deliveryOrderNo(numbered));
        dispatchService.handle(orderEvent("order.cancelled", numbered, BURGER_KING, "CANCELLED", 5));
        Assertions.assertEquals(List.of("CANCELLED"), deliveries(numbered));
        Assertions.assertEquals(orderNo(numbered), deliveryOrderNo(numbered));
    }


    /**
     * The same for delivery notifications; the events that notify nobody (a reassignment, a cancellation) leave this
     * consumer's position alone, so they never make a notifying event look stale.
     */
    @Test
    void deliveryNotifications_shouldSkipAReplayedAssignmentAndIgnoreTheEventsThatNotifyNobody() {
        PaidOrder order = paidBurgerKingOrder();
        long deliveryId = ORDER_IDS.incrementAndGet();

        deliveryNotificationService.handle(deliveryEvent(order, deliveryId, "delivery.reassigned", 2));
        Assertions.assertNull(deliveryPosition(deliveryId));
        // delivery.assigned (1) was dead-lettered; the pickup (3) is notified, then the assignment is replayed.
        deliveryNotificationService.handle(deliveryEvent(order, deliveryId, "delivery.picked_up", 3));
        double skippedBefore = staleSkipped("delivery-notification-consumer");
        deliveryNotificationService.handle(deliveryEvent(order, deliveryId, "delivery.assigned", 1));

        Assertions.assertEquals(List.of("delivery.picked_up"), notifications(order.id()));
        Assertions.assertEquals(3L, deliveryPosition(deliveryId));
        Assertions.assertEquals(skippedBefore + 1, staleSkipped("delivery-notification-consumer"));
        deliveryNotificationService.handle(deliveryEvent(order, deliveryId, "delivery.delivered", 4));
        Assertions.assertEquals(List.of("delivery.picked_up", "delivery.delivered"), notifications(order.id()));
    }


    /**
     * ADR 0002 section 14: an aftersales.case_opened replayed after the merchant answered never takes the merchant's
     * after-sales inbox back to PENDING_MERCHANT. The answer wrote the row itself (the case's next version) while the
     * consumer's position is still at the opening, so the replay meets both guards: a copy with the opening's sequence
     * is stale, and a copy without a sequence is older than the row's version. The answer's own event, arriving last,
     * changes nothing either.
     */
    @Test
    void merchantAfterSalesInbox_aCaseOpenedReplayedAfterTheMerchantsAnswer_shouldNotMoveTheRowBack() {
        long caseId = openedAfterSalesCase();
        AfterSalesEventEnvelope opened = afterSalesEvents(caseId).get(0);
        merchantAfterSalesInboxService.handle(opened);
        Assertions.assertEquals("PENDING_MERCHANT|0", afterSalesInboxRow(caseId));

        Long merchantId = jdbcTemplate.queryForObject(
                "SELECT id FROM customers WHERE email = 'merchant.burgerking@example.com'", Long.class);
        Assertions.assertEquals("REFUNDING", merchantAfterSalesService.approve(merchantId, caseId).status());
        Assertions.assertEquals("REFUNDING|1", afterSalesInboxRow(caseId));
        Object answeredAt = jdbcTemplate.queryForObject(
                "SELECT updated_at FROM merchant_after_sales_cases WHERE case_id = ?", Object.class, caseId);
        Assertions.assertEquals(1L, afterSalesPosition(caseId), "the answer did not go through the consumer");

        double skippedBefore = staleSkipped(MERCHANT_AFTER_SALES_CONSUMER);
        // The opening replayed from the DLT as a new event id, so processed_events does not catch it.
        merchantAfterSalesInboxService.handle(copyOf(opened, opened.sequence()));
        Assertions.assertEquals(skippedBefore + 1, staleSkipped(MERCHANT_AFTER_SALES_CONSUMER));
        // The same opening written before sequences existed: always applied, but the row is a version ahead.
        merchantAfterSalesInboxService.handle(copyOf(opened, null));
        Assertions.assertEquals("REFUNDING|1", afterSalesInboxRow(caseId));

        List<AfterSalesEventEnvelope> events = afterSalesEvents(caseId);
        Assertions.assertEquals(List.of("aftersales.case_opened", "aftersales.refund_approved"),
                events.stream().map(AfterSalesEventEnvelope::eventType).toList());
        merchantAfterSalesInboxService.handle(events.get(1));
        Assertions.assertEquals("REFUNDING|1", afterSalesInboxRow(caseId));
        Assertions.assertEquals(answeredAt, jdbcTemplate.queryForObject(
                "SELECT updated_at FROM merchant_after_sales_cases WHERE case_id = ?", Object.class, caseId));
        Assertions.assertEquals("APPROVED", jdbcTemplate.queryForObject(
                "SELECT merchant_decision FROM merchant_after_sales_cases WHERE case_id = ?", String.class, caseId));
        Assertions.assertEquals(2L, afterSalesPosition(caseId));
    }


    /**
     * A paid Burger King order of a new customer, checked out through the cart (notifications need the real order and
     * customer rows).
     */
    private PaidOrder paidBurgerKingOrder() {
        String email = "stale-events-" + System.nanoTime() + "@example.com";
        customerService.signUp(email, "demo123", "Stale", "Events");
        Long customerId = jdbcTemplate.queryForObject("SELECT id FROM customers WHERE email = ?", Long.class, email);
        cartService.addMenuItemToCart(customerId, jdbcTemplate.queryForObject("""
                SELECT MIN(menu_items.id)
                FROM menu_items
                JOIN restaurants ON restaurants.id = menu_items.restaurant_id
                WHERE restaurants.name = 'Burger King'
                """, Long.class));
        return new PaidOrder(
                cartService.checkoutWithIdempotency(customerId, "PAID", UUID.randomUUID().toString()).id(), customerId);
    }


    private static OrderEventEnvelope customerOrderEvent(
            PaidOrder order,
            String eventType,
            String status,
            long sequence
    ) {
        return FulfilmentTestEvents.orderEvent(
                eventType, order.id(), order.customerId(), BURGER_KING, status, null, LocalDateTime.now()
        ).withSequence(sequence);
    }


    private static DeliveryEventEnvelope deliveryEvent(
            PaidOrder order,
            long deliveryId,
            String eventType,
            long sequence
    ) {
        String eventId = UUID.randomUUID().toString();
        return new DeliveryEventEnvelope(
                eventId,
                1,
                eventType,
                "DELIVERY",
                deliveryId,
                sequence,
                LocalDateTime.now(),
                eventId,
                null,
                new DeliveryEventPayload(
                        order.id(), order.customerId(), BURGER_KING, 1L, "Demo Rider Alice", "ASSIGNED")
        );
    }


    private List<String> notifications(long orderId) {
        return jdbcTemplate.queryForList(
                "SELECT event_type FROM order_notifications WHERE order_id = ? ORDER BY id", String.class, orderId);
    }


    private Long deliveryPosition(long deliveryId) {
        List<Long> positions = jdbcTemplate.queryForList("""
                SELECT last_sequence FROM consumer_aggregate_sequences
                WHERE consumer_name = 'delivery-notification-consumer' AND aggregate_type = 'DELIVERY'
                  AND aggregate_id = ?
                """, Long.class, deliveryId);
        return positions.isEmpty() ? null : positions.get(0);
    }


    private record PaidOrder(Long id, Long customerId) {
    }


    /**
     * A customer's request on the whole of a completed Burger King order, opened through the customer's service.
     */
    private long openedAfterSalesCase() {
        PaidOrder order = paidBurgerKingOrder();
        orderService.transitionRestaurantOrder(order.id(), BURGER_KING,
                OrderStatus.PAID, OrderStatus.ACCEPTED, null, OrderActor.system());
        orderService.transitionRestaurantOrder(order.id(), BURGER_KING,
                OrderStatus.ACCEPTED, OrderStatus.PREPARING, null, OrderActor.system());
        Assertions.assertEquals(OrderLifecycleCommands.DeliveryCompletion.COMPLETED,
                orderService.completeDeliveredOrder(order.id(), OrderActor.system()));
        Long orderId = order.id();
        return afterSalesCustomerService.open(
                order.customerId(),
                orderId,
                new OpenAfterSalesBody("WHOLE_ORDER", null, "MISSING_ITEM", "The fries were missing."),
                "stale-open-" + orderId
        ).id();
    }


    private List<AfterSalesEventEnvelope> afterSalesEvents(long caseId) {
        return jdbcTemplate.queryForList("""
                        SELECT payload
                        FROM outbox_events
                        WHERE aggregate_type = 'AFTER_SALES_CASE'
                          AND aggregate_id = ?
                        ORDER BY aggregate_sequence
                        """, String.class, caseId).stream()
                .map(payload -> eventContracts.read(EventTopic.AFTER_SALES_EVENTS, payload, AfterSalesEventEnvelope.class))
                .toList();
    }


    /**
     * {@code event} under a new event id, with {@code sequence}.
     */
    private static AfterSalesEventEnvelope copyOf(AfterSalesEventEnvelope event, Long sequence) {
        return new AfterSalesEventEnvelope("replayed-" + UUID.randomUUID(), event.eventVersion(), event.eventType(),
                event.aggregateType(), event.aggregateId(), sequence, event.occurredAt(), event.correlationId(),
                event.idempotencyKey(), event.data());
    }


    /**
     * "status|case version" of the case's row in the merchant's after-sales inbox.
     */
    private String afterSalesInboxRow(long caseId) {
        return jdbcTemplate.queryForObject(
                "SELECT status || '|' || CAST(case_version AS VARCHAR) FROM merchant_after_sales_cases WHERE case_id = ?",
                String.class, caseId);
    }


    private Long afterSalesPosition(long caseId) {
        return jdbcTemplate.queryForObject("""
                SELECT last_sequence FROM consumer_aggregate_sequences
                WHERE consumer_name = ? AND aggregate_type = 'AFTER_SALES_CASE' AND aggregate_id = ?
                """, Long.class, MERCHANT_AFTER_SALES_CONSUMER, caseId);
    }


    private Long position(String consumer, long orderId) {
        List<Long> positions = jdbcTemplate.queryForList("""
                SELECT last_sequence FROM consumer_aggregate_sequences
                WHERE consumer_name = ? AND aggregate_type = 'ORDER' AND aggregate_id = ?
                """, Long.class, consumer, orderId);
        return positions.isEmpty() ? null : positions.get(0);
    }


    private List<String> deadlines(long orderId) {
        return jdbcTemplate.queryForList(
                "SELECT deadline_type FROM order_deadlines WHERE order_id = ? ORDER BY deadline_type", String.class, orderId);
    }


    private List<String> deliveries(long orderId) {
        return jdbcTemplate.queryForList("SELECT status FROM deliveries WHERE order_id = ?", String.class, orderId);
    }


    /**
     * A Snowflake-sized order number (past 2^53) for an order of these tests.
     */
    private static long orderNo(long orderId) {
        return 7_254_189_912_000_000_000L + orderId * 10;
    }


    private Long inboxOrderNo(long orderId) {
        return jdbcTemplate.queryForObject(
                "SELECT order_no FROM merchant_orders WHERE order_id = ?", Long.class, orderId);
    }


    private Long deliveryOrderNo(long orderId) {
        return jdbcTemplate.queryForObject("SELECT order_no FROM deliveries WHERE order_id = ?", Long.class, orderId);
    }


    private String inboxStatus(long orderId) {
        return jdbcTemplate.queryForObject("SELECT status FROM merchant_orders WHERE order_id = ?", String.class, orderId);
    }


    private Object paidAt(long orderId) {
        return jdbcTemplate.queryForObject("SELECT paid_at FROM merchant_orders WHERE order_id = ?", Object.class, orderId);
    }


    /**
     * Over all event types.
     */
    private double staleSkipped(String consumer) {
        return meterRegistry.find("onlineorder.events.stale_skipped").tag("consumer", consumer).counters().stream()
                .mapToDouble(Counter::count)
                .sum();
    }
}
