package io.github.luc1ferxx.foodbank.fulfilment.merchant;


import io.github.luc1ferxx.foodbank.fulfilment.AfterCommit;
import io.github.luc1ferxx.foodbank.fulfilment.FulfilmentEvents;
import io.github.luc1ferxx.foodbank.messaging.MerchantEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.MerchantEventPayload;
import io.github.luc1ferxx.foodbank.messaging.OrderEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.OrderEventPayload;
import io.github.luc1ferxx.foodbank.observability.ApplicationMetricsService;
import io.github.luc1ferxx.foodbank.push.PushRecipient;
import io.github.luc1ferxx.foodbank.push.PushSignals;
import io.github.luc1ferxx.foodbank.push.PushTopic;
import io.github.luc1ferxx.foodbank.service.EventSequenceTracker;
import io.github.luc1ferxx.foodbank.service.OrderEventOutboxService;
import io.github.luc1ferxx.foodbank.service.ProcessedEventService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;


import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntSupplier;


/**
 * Builds the merchant order inbox from order events (merchant consumer group). order.paid adds the order to its
 * restaurant's inbox; later order events move the row forward, never back. Each event is applied once per
 * consumer (processed_events, in the same transaction as the inbox write), and the unique order_id makes a second
 * order.paid for one order a no-op as well.
 *
 * <p>Events can arrive out of order: an order.paid dead-lettered from this group and replayed after the order was
 * cancelled, for example. A later event that finds no row creates it with the status it reports (a tombstone for
 * order.cancelled), without a paid_at, so the merchant does not see it yet. The replayed order.paid then only sets
 * paid_at and leaves the status alone: the row shows up with the order's real status instead of a stale PAID that no
 * merchant command could ever resolve. Both writes go through the unique order_id, so a concurrent order.paid and
 * order.cancelled end in the same state in either order.
 *
 * <p>Staffing: when order.paid adds a new PAID row and the restaurant has at least one active merchant account, the
 * module publishes merchant.order_received (merchant topic, same transaction through the outbox) with the payment
 * time. With timeouts enabled it also stores the deadline on this row and sends it in that event. Both use the
 * later of payment and receipt, giving the merchant a full window even after a backlog. An unstaffed restaurant
 * gets no such event. Its paid orders wait in the inbox for a merchant or admin. Staffing is decided when the
 * inbox receives the order: a merchant deactivated before that leaves the order without a deadline, one deactivated
 * afterwards does not remove a deadline that was already set. An order.paid that only completes a row a later event
 * created (see above) publishes nothing: the order has already moved on.
 *
 * <p>Orders without a restaurant (placed before single-restaurant carts) are not shown to merchants.
 *
 * <p>A row keeps the order's currency from the event; an event published before orders carried one is USD, the
 * currency of every order of that time.
 *
 * <p>The order's public number (data.order_no, order events version 2) is stored with the row that an event creates.
 * A row that has none yet (only version 1 events reached it) gets it from the next event that carries it, a stale one
 * included: the number never changes, so no event order can make it wrong, and a stored one is never replaced.
 */
@Service
public class MerchantInboxService {

    static final String MERCHANT_INBOX_CONSUMER = "merchant-inbox-consumer";
    static final String MERCHANT_ORDER_AGGREGATE = "MERCHANT_ORDER";

    /**
     * The schema version of merchant.order_received written here:
     * event-schemas/merchant-events/merchant.order_received/v2.json.
     */
    static final int MERCHANT_EVENT_VERSION = 2;

    private static final Logger LOGGER = LoggerFactory.getLogger(MerchantInboxService.class);

    private static final List<String> BEFORE_ACCEPTED = List.of("PAID");
    private static final List<String> BEFORE_PREPARING = List.of("PAID", "ACCEPTED");
    private static final List<String> NOT_FINISHED = List.of("PAID", "ACCEPTED", "PREPARING");
    private static final Set<String> HANDLED_EVENT_TYPES = Set.of(
            FulfilmentEvents.ORDER_PAID,
            FulfilmentEvents.ORDER_ACCEPTED,
            FulfilmentEvents.ORDER_PREPARING,
            FulfilmentEvents.ORDER_COMPLETED,
            FulfilmentEvents.ORDER_CANCELLED
    );

    private final MerchantOrderRepository merchantOrderRepository;
    private final MerchantAccountRepository merchantAccountRepository;
    private final OrderEventOutboxService outboxService;
    private final ApplicationMetricsService metricsService;
    private final ObjectMapper objectMapper;
    private final ProcessedEventService processedEventService;
    private final EventSequenceTracker sequenceTracker;
    private final PushSignals pushSignals;
    private final String merchantTopic;
    private final Duration acceptTimeout;
    private final boolean acceptTimeoutEnabled;


    public MerchantInboxService(
            MerchantOrderRepository merchantOrderRepository,
            MerchantAccountRepository merchantAccountRepository,
            OrderEventOutboxService outboxService,
            ApplicationMetricsService metricsService,
            ObjectMapper objectMapper,
            ProcessedEventService processedEventService,
            EventSequenceTracker sequenceTracker,
            PushSignals pushSignals,
            @Value("${app.fulfilment.merchant-topic:merchant-events}") String merchantTopic,
            @Value("${app.fulfilment.accept-timeout:10m}") Duration acceptTimeout,
            @Value("${app.fulfilment.accept-timeout-enabled:true}") boolean acceptTimeoutEnabled
    ) {
        this.merchantOrderRepository = merchantOrderRepository;
        this.merchantAccountRepository = merchantAccountRepository;
        this.outboxService = outboxService;
        this.metricsService = metricsService;
        this.objectMapper = objectMapper;
        this.processedEventService = processedEventService;
        this.sequenceTracker = sequenceTracker;
        this.pushSignals = pushSignals;
        this.merchantTopic = merchantTopic;
        this.acceptTimeout = acceptTimeout;
        this.acceptTimeoutEnabled = acceptTimeoutEnabled;
    }


    /**
     * An event older (by sequence) than the last order event this consumer applied for the order is stale: the row
     * already reflects a later state, so its status stays. A stale order.paid still records the payment time when the
     * row has none (a later event created it first), exactly like an order.paid without a sequence that finds a row,
     * and any stale event still records the order number when the row has none.
     *
     * <p>A handled event that changed the restaurant's row signals its merchants' streams (push topic
     * {@code merchant.orders}) after the commit.
     */
    @Transactional
    public void handle(OrderEventEnvelope event) {
        if (event == null || !HANDLED_EVENT_TYPES.contains(event.eventType())) {
            return;
        }
        OrderEventPayload data = event.data();
        if (event.aggregateId() == null || data == null || data.restaurantId() == null) {
            return;
        }
        if (!processedEventService.markIfUnseen(MERCHANT_INBOX_CONSUMER, event)) {
            return;
        }

        int changed = apply(event, data);
        if (changed > 0) {
            pushSignals.publish(PushRecipient.restaurant(data.restaurantId()), PushTopic.MERCHANT_ORDERS);
        }
    }


    /**
     * @return the inbox rows the event inserted or updated
     */
    private int apply(OrderEventEnvelope event, OrderEventPayload data) {
        LocalDateTime now = LocalDateTime.now();
        Long orderId = event.aggregateId();
        if (!sequenceTracker.advance(MERCHANT_INBOX_CONSUMER, event)) {
            int changed = 0;
            if (FulfilmentEvents.ORDER_PAID.equals(event.eventType())) {
                changed += merchantOrderRepository.recordPayment(
                        orderId, event.occurredAt() == null ? now : event.occurredAt(), now);
            }
            return changed + recordOrderNo(orderId, data);
        }
        return switch (event.eventType()) {
            case FulfilmentEvents.ORDER_PAID -> {
                LocalDateTime paidAt = event.occurredAt() == null ? now : event.occurredAt();
                int activeMerchants = merchantAccountRepository.countActiveByRestaurantId(data.restaurantId());
                // The same instant goes to the inbox and timeout consumer. A replay after a configuration change
                // must not move an already announced deadline. Clock skew can put payment after receipt.
                LocalDateTime acceptBy = activeMerchants > 0 && acceptTimeoutEnabled
                        ? (paidAt.isAfter(now) ? paidAt : now).plus(acceptTimeout) : null;
                int inserted = merchantOrderRepository.insertPaidOrderIfAbsent(
                        orderId,
                        data.orderNo(),
                        data.restaurantId(),
                        data.customerId(),
                        data.totalPrice(),
                        data.currencyCode(),
                        serializeItems(data),
                        paidAt,
                        now,
                        acceptBy
                );
                if (inserted == 0) {
                    yield merchantOrderRepository.recordPayment(orderId, paidAt, now) + recordOrderNo(orderId, data);
                }
                // Record only newly visible paid orders. A rollback, duplicate or late backfill adds no sample.
                if (event.occurredAt() != null) {
                    AfterCommit.run(() -> metricsService.recordMerchantInboxDelay(paidAt, now));
                }
                announceIfStaffed(event, orderId, data.restaurantId(), paidAt, now, activeMerchants, acceptBy);
                yield inserted;
            }
            case FulfilmentEvents.ORDER_ACCEPTED -> advanceOrInsert(orderId, data, "ACCEPTED", null, now,
                    () -> merchantOrderRepository.advanceStatus(orderId, BEFORE_ACCEPTED, "ACCEPTED", now));
            case FulfilmentEvents.ORDER_PREPARING -> advanceOrInsert(orderId, data, "PREPARING", null, now,
                    () -> merchantOrderRepository.advanceStatus(orderId, BEFORE_PREPARING, "PREPARING", now));
            case FulfilmentEvents.ORDER_COMPLETED -> advanceOrInsert(orderId, data, "COMPLETED", null, now,
                    () -> merchantOrderRepository.advanceStatus(orderId, NOT_FINISHED, "COMPLETED", now));
            case FulfilmentEvents.ORDER_CANCELLED -> advanceOrInsert(orderId, data, "CANCELLED", data.reason(), now,
                    () -> merchantOrderRepository.cancel(orderId, NOT_FINISHED, data.reason(), now));
            default -> 0;
        };
    }


    /**
     * A later event: creates the row with the status it reports when the order has none yet, otherwise moves the
     * existing row forward ({@code advance}) and gives it the order number.
     *
     * @return the rows inserted or updated
     */
    private int advanceOrInsert(
            Long orderId,
            OrderEventPayload data,
            String status,
            String cancelReason,
            LocalDateTime now,
            IntSupplier advance
    ) {
        if (insertUnpaidIfAbsent(orderId, data, status, cancelReason, now) == 1) {
            return 1;
        }
        return advance.getAsInt() + recordOrderNo(orderId, data);
    }


    /**
     * Gives an existing row the order number the event carries, unless the row has one already.
     *
     * @return 1 when the row got the number, else 0
     */
    private int recordOrderNo(Long orderId, OrderEventPayload data) {
        if (data.orderNo() != null) {
            return merchantOrderRepository.recordOrderNo(orderId, data.orderNo());
        }
        return 0;
    }


    /**
     * Publishes merchant.order_received when the restaurant has an active merchant account; counts the order as
     * staffed or unstaffed either way.
     */
    private void announceIfStaffed(
            OrderEventEnvelope paid,
            Long orderId,
            Long restaurantId,
            LocalDateTime paidAt,
            LocalDateTime now,
            int activeMerchants,
            LocalDateTime acceptBy
    ) {
        if (activeMerchants == 0) {
            AfterCommit.run(() -> metricsService.recordMerchantOrderReceived("unstaffed"));
            LOGGER.info(
                    "Paid order {} reached restaurant {}, which has no active merchant account: no accept deadline",
                    orderId,
                    restaurantId
            );
            return;
        }

        String eventId = UUID.randomUUID().toString();
        MerchantEventEnvelope envelope = new MerchantEventEnvelope(
                eventId,
                MERCHANT_EVENT_VERSION,
                FulfilmentEvents.MERCHANT_ORDER_RECEIVED,
                MERCHANT_ORDER_AGGREGATE,
                orderId,
                now,
                paid.correlationId() == null ? eventId : paid.correlationId(),
                null,
                new MerchantEventPayload(orderId, restaurantId, paidAt, activeMerchants, acceptBy)
        );
        outboxService.enqueueEvent(merchantTopic, String.valueOf(orderId), envelope);
        AfterCommit.run(() -> metricsService.recordMerchantOrderReceived("staffed"));
    }


    /**
     * @return 1 when this event created the order's row (it reached the group before order.paid), with the order
     * number when the event carries one; 0 when the order already has one
     */
    private int insertUnpaidIfAbsent(
            Long orderId,
            OrderEventPayload data,
            String status,
            String cancelReason,
            LocalDateTime now
    ) {
        return merchantOrderRepository.insertUnpaidOrderIfAbsent(
                orderId,
                data.orderNo(),
                data.restaurantId(),
                data.customerId(),
                status,
                data.totalPrice(),
                data.currencyCode(),
                serializeItems(data),
                cancelReason,
                now
        );
    }


    private String serializeItems(OrderEventPayload data) {
        try {
            return objectMapper.writeValueAsString(data.items() == null ? List.of() : data.items());
        } catch (JacksonException ex) {
            throw new IllegalStateException("Unable to serialize order items for the merchant inbox", ex);
        }
    }
}
