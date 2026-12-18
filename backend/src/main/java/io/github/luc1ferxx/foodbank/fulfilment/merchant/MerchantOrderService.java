package io.github.luc1ferxx.foodbank.fulfilment.merchant;


import io.github.luc1ferxx.foodbank.datasource.ReadOnlyTransactions;
import io.github.luc1ferxx.foodbank.exception.ResourceNotFoundException;
import io.github.luc1ferxx.foodbank.fulfilment.AfterCommit;
import io.github.luc1ferxx.foodbank.model.OrderActor;
import io.github.luc1ferxx.foodbank.fulfilment.order.OrderLifecycleCommands;
import io.github.luc1ferxx.foodbank.fulfilment.order.OrderLifecycleCommands.RestaurantOrderTransition;
import io.github.luc1ferxx.foodbank.model.OrderDto;
import io.github.luc1ferxx.foodbank.model.OrderHistoryItemDto;
import io.github.luc1ferxx.foodbank.model.OrderStatus;
import io.github.luc1ferxx.foodbank.observability.ApplicationMetricsService;
import io.github.luc1ferxx.foodbank.push.PushRecipient;
import io.github.luc1ferxx.foodbank.push.PushSignals;
import io.github.luc1ferxx.foodbank.push.PushTopic;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;


import java.time.LocalDateTime;
import java.util.List;


/**
 * The merchant's view of and decisions on the orders of their restaurant.
 *
 * <p>Every command is scoped to the merchant's restaurant twice: the inbox row is looked up (and locked) by order id
 * and restaurant id, and the order module checks the order's restaurant again under its row lock. An order of
 * another restaurant is reported as 404, the same as an order that does not exist. The order transition, its
 * outbox event and the inbox update commit in one transaction.
 *
 * <p>The caller passes the merchant's customer id, resolved from the login by the web layer like every other
 * controller does; the module only reads its own tables.
 */
@Service
public class MerchantOrderService {

    private static final Logger LOGGER = LoggerFactory.getLogger(MerchantOrderService.class);
    private static final TypeReference<List<OrderHistoryItemDto>> ITEMS_TYPE = new TypeReference<>() {
    };

    private final MerchantAccountRepository merchantAccountRepository;
    private final MerchantOrderRepository merchantOrderRepository;
    private final OrderLifecycleCommands orderLifecycleCommands;
    private final ApplicationMetricsService metricsService;
    private final ObjectMapper objectMapper;
    private final ReadOnlyTransactions readOnlyTransactions;
    private final PushSignals pushSignals;


    public MerchantOrderService(
            MerchantAccountRepository merchantAccountRepository,
            MerchantOrderRepository merchantOrderRepository,
            OrderLifecycleCommands orderLifecycleCommands,
            ApplicationMetricsService metricsService,
            ObjectMapper objectMapper,
            ReadOnlyTransactions readOnlyTransactions,
            PushSignals pushSignals
    ) {
        this.merchantAccountRepository = merchantAccountRepository;
        this.merchantOrderRepository = merchantOrderRepository;
        this.orderLifecycleCommands = orderLifecycleCommands;
        this.metricsService = metricsService;
        this.objectMapper = objectMapper;
        this.readOnlyTransactions = readOnlyTransactions;
        this.pushSignals = pushSignals;
    }


    /** The legacy list keeps its array shape and does not pay for a count. */
    public List<MerchantOrderDto> getOrders(Long merchantCustomerId, String status, int limit) {
        Long restaurantId = requireRestaurantId(merchantCustomerId);
        String filter = normalizeFilter(status);
        List<MerchantOrderEntity> orders = readOnlyTransactions.read("MerchantOrderService.getOrders",
                () -> findPage(restaurantId, filter, null, Math.clamp(limit, 1, 100)));
        return orders.stream().map(this::toDto).toList();
    }


    /**
     * Check the account on the primary before the read-only transaction. The count is read after the rows:
     * an order that arrives or is decided in between changes it first, and the rows on the next read.
     * Fetch one extra row to detect the next page.
     */
    public MerchantOrderPage getOrderPage(Long merchantCustomerId, String status, int limit, String cursor) {
        Long restaurantId = requireRestaurantId(merchantCustomerId);
        String filter = normalizeFilter(status);
        MerchantOrderCursor after = MerchantOrderCursor.decode(cursor, restaurantId, filter);
        int size = Math.clamp(limit, 1, 100);
        record Page(List<MerchantOrderEntity> rows, long waiting) {}
        Page page = readOnlyTransactions.read("MerchantOrderService.getOrderPage", () -> new Page(
                findPage(restaurantId, filter, after, size + 1), merchantOrderRepository.countWaiting(restaurantId)));
        String next = page.rows().size() > size ? MerchantOrderCursor.encode(filter, page.rows().get(size - 1)) : null;
        return new MerchantOrderPage(page.rows().stream().limit(size).map(this::toDto).toList(), page.waiting(), next);
    }


    private String normalizeFilter(String status) {
        return status == null || status.isBlank() ? null : OrderStatus.normalize(status).name();
    }


    private List<MerchantOrderEntity> findPage(
            Long restaurantId, String filter, MerchantOrderCursor after, int limit
    ) {
        if (filter == null) {
            return after == null ? merchantOrderRepository.findPageByRestaurantId(restaurantId, limit)
                    : merchantOrderRepository.findNextPage(restaurantId, after.at(), after.id(), limit);
        }
        if (OrderStatus.PAID.name().equals(filter)) {
            return after == null ? merchantOrderRepository.findQueueByRestaurantId(restaurantId, limit)
                    : merchantOrderRepository.findQueueAfter(restaurantId, after.undated(), after.at(), after.id(), limit);
        }
        return after == null ? merchantOrderRepository.findPageByRestaurantIdAndStatus(restaurantId, filter, limit)
                : merchantOrderRepository.findNextPageByStatus(restaurantId, filter, after.at(), after.id(), limit);
    }


    @Transactional
    public MerchantOrderDto accept(Long merchantCustomerId, Long orderId) {
        return decide(merchantCustomerId, orderId, OrderStatus.PAID, OrderStatus.ACCEPTED, null, "accepted");
    }


    @Transactional
    public MerchantOrderDto reject(Long merchantCustomerId, Long orderId, String reason) {
        String cancelReason = OrderLifecycleCommands.MERCHANT_REJECTED + ": " + reason.trim();
        return decide(merchantCustomerId, orderId, OrderStatus.PAID, OrderStatus.CANCELLED, cancelReason, "rejected");
    }


    @Transactional
    public MerchantOrderDto markPreparing(Long merchantCustomerId, Long orderId) {
        return decide(merchantCustomerId, orderId, OrderStatus.ACCEPTED, OrderStatus.PREPARING, null, null);
    }


    private MerchantOrderDto decide(
            Long merchantCustomerId,
            Long orderId,
            OrderStatus requiredStatus,
            OrderStatus targetStatus,
            String cancelReason,
            String decision
    ) {
        Long restaurantId = requireRestaurantId(merchantCustomerId);
        MerchantOrderEntity inboxOrder = merchantOrderRepository.lockByOrderIdAndRestaurantId(orderId, restaurantId);
        if (inboxOrder == null) {
            throw new ResourceNotFoundException("Order not found");
        }

        RestaurantOrderTransition transition = orderLifecycleCommands.transitionRestaurantOrder(
                orderId,
                restaurantId,
                requiredStatus,
                targetStatus,
                cancelReason,
                OrderActor.merchant(merchantCustomerId)
        );
        OrderDto order = transition.order();
        LocalDateTime now = LocalDateTime.now();
        merchantOrderRepository.updateStatus(inboxOrder.id(), order.status(), order.cancelReason(), now);
        if (!order.status().equals(inboxOrder.status())) {
            // The restaurant's other merchant tabs and logins re-read the inbox (push topic merchant.orders).
            pushSignals.publish(PushRecipient.restaurant(restaurantId), PushTopic.MERCHANT_ORDERS);
        }

        // Count only a decision this command made: not a retry, and not an order an admin had already moved before
        // this inbox row caught up (the order module reports which).
        if (transition.changed() && decision != null) {
            AfterCommit.run(() -> metricsService.recordMerchantDecision(decision));
        }
        LOGGER.info(
                "Merchant order command: restaurant_id={}, order_id={}, from={}, to={}, status={}",
                restaurantId,
                orderId,
                inboxOrder.status(),
                targetStatus,
                order.status()
        );
        return toDto(new MerchantOrderEntity(
                inboxOrder.id(),
                inboxOrder.orderId(),
                inboxOrder.orderNo(),
                inboxOrder.restaurantId(),
                inboxOrder.customerId(),
                order.status(),
                inboxOrder.totalPrice(),
                inboxOrder.items(),
                order.cancelReason(),
                inboxOrder.paidAt(),
                inboxOrder.createdAt(),
                now,
                inboxOrder.currency(),
                null
        ));
    }


    /**
     * Looked up on every request, so a deactivation takes effect on the merchant's next request even though the
     * session still carries ROLE_MERCHANT.
     *
     * @throws AccessDeniedException (403) when the login is not bound to a restaurant or the account is deactivated
     */
    private Long requireRestaurantId(Long merchantCustomerId) {
        return MerchantAccounts.requireActiveRestaurantId(merchantAccountRepository, merchantCustomerId);
    }


    private MerchantOrderDto toDto(MerchantOrderEntity entity) {
        return new MerchantOrderDto(
                entity.orderId(),
                entity.orderNo(),
                entity.restaurantId(),
                entity.customerId(),
                entity.status(),
                entity.totalPrice(),
                entity.currency(),
                readItems(entity.items(), entity.currency()),
                entity.cancelReason(),
                entity.paidAt(),
                entity.updatedAt(),
                "PAID".equals(entity.status()) ? entity.acceptBy() : null
        );
    }


    /**
     * The order lines stored with the inbox row, priced in the row's currency (an order is single-currency; the lines
     * of an order event carry no currency of their own).
     */
    private List<MerchantOrderDto.Item> readItems(String items, String currency) {
        try {
            return objectMapper.readValue(items, ITEMS_TYPE).stream()
                    .map(item -> new MerchantOrderDto.Item(
                            item.menuItemId(),
                            item.menuItemName(),
                            item.price(),
                            currency,
                            item.quantity()
                    ))
                    .toList();
        } catch (JacksonException ex) {
            throw new IllegalStateException("Unable to read merchant order items", ex);
        }
    }
}
