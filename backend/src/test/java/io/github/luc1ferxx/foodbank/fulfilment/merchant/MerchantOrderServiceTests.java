package io.github.luc1ferxx.foodbank.fulfilment.merchant;


import io.github.luc1ferxx.foodbank.datasource.ReadOnlyTransactions;
import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.exception.ResourceNotFoundException;
import io.github.luc1ferxx.foodbank.model.OrderActor;
import io.github.luc1ferxx.foodbank.fulfilment.order.OrderLifecycleCommands;
import io.github.luc1ferxx.foodbank.fulfilment.order.OrderLifecycleCommands.RestaurantOrderTransition;
import io.github.luc1ferxx.foodbank.model.OrderDto;
import io.github.luc1ferxx.foodbank.model.OrderStatus;
import io.github.luc1ferxx.foodbank.money.Money;
import io.github.luc1ferxx.foodbank.observability.ApplicationMetricsService;
import io.github.luc1ferxx.foodbank.push.PushRecipient;
import io.github.luc1ferxx.foodbank.push.PushSignals;
import io.github.luc1ferxx.foodbank.push.PushTopic;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import tools.jackson.databind.json.JsonMapper;


import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;


@ExtendWith(MockitoExtension.class)
class MerchantOrderServiceTests {

    private static final long MERCHANT_CUSTOMER_ID = 40L;
    private static final long RESTAURANT_ID = 2L;
    private static final long ORDER_ID = 10L;
    private static final long ORDER_NO = 7_254_189_912_938_504_192L;
    private static final OrderActor MERCHANT = OrderActor.merchant(MERCHANT_CUSTOMER_ID);

    @Mock
    private MerchantAccountRepository merchantAccountRepository;

    @Mock
    private MerchantOrderRepository merchantOrderRepository;

    @Mock
    private OrderLifecycleCommands orderLifecycleCommands;

    @Mock
    private ApplicationMetricsService metricsService;

    @Mock
    private PushSignals pushSignals;

    @Mock
    private PlatformTransactionManager transactionManager;

    private MerchantOrderService service;


    @BeforeEach
    void setup() {
        service = new MerchantOrderService(
                merchantAccountRepository,
                merchantOrderRepository,
                orderLifecycleCommands,
                metricsService,
                JsonMapper.builder().build(),
                new ReadOnlyTransactions(transactionManager),
                pushSignals
        );
    }


    @Test
    void accept_shouldTransitionTheOrderAndUpdateTheInboxInOneCommand() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID))
                .thenReturn(inboxOrder("PAID"));
        Mockito.when(orderLifecycleCommands.transitionRestaurantOrder(
                ORDER_ID, RESTAURANT_ID, OrderStatus.PAID, OrderStatus.ACCEPTED, null, MERCHANT)).thenReturn(changed("ACCEPTED", null));

        MerchantOrderDto accepted = service.accept(MERCHANT_CUSTOMER_ID, ORDER_ID);

        Assertions.assertEquals("ACCEPTED", accepted.status());
        Assertions.assertEquals(ORDER_ID, accepted.orderId());
        Assertions.assertEquals(ORDER_NO, accepted.orderNo());
        Assertions.assertEquals(1, accepted.items().size());
        Assertions.assertEquals("Whopper Meal", accepted.items().get(0).menuItemName());
        // The stored lines carry no currency: they are priced in the inbox row's.
        Assertions.assertEquals("USD", accepted.currency());
        Assertions.assertEquals("USD", accepted.items().get(0).currency());
        Mockito.verify(merchantOrderRepository).updateStatus(
                Mockito.eq(1L), Mockito.eq("ACCEPTED"), Mockito.isNull(), Mockito.any(LocalDateTime.class));
        Mockito.verify(metricsService).recordMerchantDecision("accepted");
        Mockito.verify(pushSignals).publish(PushRecipient.restaurant(RESTAURANT_ID), PushTopic.MERCHANT_ORDERS);
    }


    /**
     * ADR 0002 I14 (section 4.1): the account is checked first; the inbox row is locked before the order module locks
     * the order row, and the inbox is updated after the order transition.
     */
    @Test
    void decide_shouldLockTheInboxRowBeforeTheOrderAndUpdateItAfterTheTransition() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID))
                .thenReturn(inboxOrder("PAID"));
        Mockito.when(orderLifecycleCommands.transitionRestaurantOrder(
                ORDER_ID, RESTAURANT_ID, OrderStatus.PAID, OrderStatus.ACCEPTED, null, MERCHANT)).thenReturn(changed("ACCEPTED", null));

        service.accept(MERCHANT_CUSTOMER_ID, ORDER_ID);

        InOrder steps = Mockito.inOrder(merchantAccountRepository, merchantOrderRepository, orderLifecycleCommands);
        steps.verify(merchantAccountRepository).findByCustomerId(MERCHANT_CUSTOMER_ID);
        steps.verify(merchantOrderRepository).lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID);
        steps.verify(orderLifecycleCommands).transitionRestaurantOrder(
                ORDER_ID, RESTAURANT_ID, OrderStatus.PAID, OrderStatus.ACCEPTED, null, MERCHANT);
        steps.verify(merchantOrderRepository).updateStatus(
                Mockito.eq(1L), Mockito.eq("ACCEPTED"), Mockito.isNull(), Mockito.any(LocalDateTime.class));
        Mockito.verifyNoMoreInteractions(merchantAccountRepository, merchantOrderRepository, orderLifecycleCommands);
    }


    @Test
    void accept_whenOrderIsNotInThisRestaurantsInbox_shouldReturnNotFoundWithoutTouchingTheOrder() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID)).thenReturn(null);

        Assertions.assertThrows(ResourceNotFoundException.class, () -> service.accept(MERCHANT_CUSTOMER_ID, ORDER_ID));

        Mockito.verifyNoInteractions(orderLifecycleCommands, metricsService);
    }


    @Test
    void accept_whenLoginIsNotBoundToARestaurant_shouldBeForbidden() {
        Mockito.when(merchantAccountRepository.findByCustomerId(MERCHANT_CUSTOMER_ID)).thenReturn(null);

        Assertions.assertThrows(AccessDeniedException.class, () -> service.accept(MERCHANT_CUSTOMER_ID, ORDER_ID));

        Mockito.verifyNoInteractions(merchantOrderRepository, orderLifecycleCommands);
    }


    @Test
    void everyCommand_whenTheMerchantAccountIsDeactivated_shouldBeForbidden() {
        Mockito.when(merchantAccountRepository.findByCustomerId(MERCHANT_CUSTOMER_ID)).thenReturn(new MerchantAccountEntity(
                1L, MERCHANT_CUSTOMER_ID, RESTAURANT_ID, false, LocalDateTime.now(), LocalDateTime.now()));

        Assertions.assertThrows(AccessDeniedException.class, () -> service.accept(MERCHANT_CUSTOMER_ID, ORDER_ID));
        Assertions.assertThrows(AccessDeniedException.class, () -> service.markPreparing(MERCHANT_CUSTOMER_ID, ORDER_ID));
        Assertions.assertThrows(
                AccessDeniedException.class, () -> service.reject(MERCHANT_CUSTOMER_ID, ORDER_ID, "closed"));
        Assertions.assertThrows(AccessDeniedException.class, () -> service.getOrders(MERCHANT_CUSTOMER_ID, null, 50));

        Mockito.verifyNoInteractions(merchantOrderRepository, orderLifecycleCommands);
    }


    @Test
    void accept_whenOrderAlreadyTimedOut_shouldPropagateTheConflictWithoutUpdatingTheInbox() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID))
                .thenReturn(inboxOrder("PAID"));
        Mockito.when(orderLifecycleCommands.transitionRestaurantOrder(
                        ORDER_ID, RESTAURANT_ID, OrderStatus.PAID, OrderStatus.ACCEPTED, null, MERCHANT))
                .thenThrow(new ConflictException(OrderLifecycleCommands.ORDER_STATUS_CONFLICT, "Order is CANCELLED"));

        Assertions.assertThrows(ConflictException.class, () -> service.accept(MERCHANT_CUSTOMER_ID, ORDER_ID));

        Mockito.verify(merchantOrderRepository, Mockito.never())
                .updateStatus(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), Mockito.any());
        Mockito.verifyNoInteractions(metricsService);
    }


    @Test
    void accept_whenRepeated_shouldNotCountASecondDecision() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID))
                .thenReturn(inboxOrder("ACCEPTED"));
        Mockito.when(orderLifecycleCommands.transitionRestaurantOrder(
                ORDER_ID, RESTAURANT_ID, OrderStatus.PAID, OrderStatus.ACCEPTED, null, MERCHANT)).thenReturn(unchanged("ACCEPTED", null));

        Assertions.assertEquals("ACCEPTED", service.accept(MERCHANT_CUSTOMER_ID, ORDER_ID).status());

        // The inbox row was ACCEPTED already: no decision to count, nothing for the other tabs to re-read.
        Mockito.verifyNoInteractions(metricsService, pushSignals);
    }


    @Test
    void accept_whenAnAdminAcceptedTheOrderBeforeTheInboxCaughtUp_shouldNotCountADecision() {
        bindMerchant();
        // The inbox still says PAID: the merchant consumer has not seen order.accepted yet.
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID))
                .thenReturn(inboxOrder("PAID"));
        Mockito.when(orderLifecycleCommands.transitionRestaurantOrder(
                ORDER_ID, RESTAURANT_ID, OrderStatus.PAID, OrderStatus.ACCEPTED, null, MERCHANT)).thenReturn(unchanged("ACCEPTED", null));

        Assertions.assertEquals("ACCEPTED", service.accept(MERCHANT_CUSTOMER_ID, ORDER_ID).status());

        Mockito.verify(merchantOrderRepository).updateStatus(
                Mockito.eq(1L), Mockito.eq("ACCEPTED"), Mockito.isNull(), Mockito.any(LocalDateTime.class));
        Mockito.verifyNoInteractions(metricsService);
    }


    @Test
    void reject_shouldCancelWithTheMerchantsReason() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID))
                .thenReturn(inboxOrder("PAID"));
        Mockito.when(orderLifecycleCommands.transitionRestaurantOrder(
                        ORDER_ID, RESTAURANT_ID, OrderStatus.PAID, OrderStatus.CANCELLED, "MERCHANT_REJECTED: Sold out", MERCHANT))
                .thenReturn(changed("CANCELLED", "MERCHANT_REJECTED: Sold out"));

        MerchantOrderDto rejected = service.reject(MERCHANT_CUSTOMER_ID, ORDER_ID, "  Sold out ");

        Assertions.assertEquals("CANCELLED", rejected.status());
        Assertions.assertEquals("MERCHANT_REJECTED: Sold out", rejected.cancelReason());
        Mockito.verify(metricsService).recordMerchantDecision("rejected");
    }


    @Test
    void reject_whenTheAcceptTimeoutCancelledTheOrderFirst_shouldConflictAndNotCountARejection() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID))
                .thenReturn(inboxOrder("PAID"));
        Mockito.when(orderLifecycleCommands.transitionRestaurantOrder(
                        ORDER_ID, RESTAURANT_ID, OrderStatus.PAID, OrderStatus.CANCELLED, "MERCHANT_REJECTED: Sold out", MERCHANT))
                .thenThrow(new ConflictException(
                        OrderLifecycleCommands.ORDER_STATUS_CONFLICT, "Order is CANCELLED (MERCHANT_TIMEOUT)"));

        Assertions.assertThrows(ConflictException.class, () -> service.reject(MERCHANT_CUSTOMER_ID, ORDER_ID, "Sold out"));

        Mockito.verify(merchantOrderRepository, Mockito.never())
                .updateStatus(Mockito.anyLong(), Mockito.anyString(), Mockito.any(), Mockito.any());
        Mockito.verifyNoInteractions(metricsService);
    }


    @Test
    void reject_whenRepeated_shouldReturnTheRejectionWithoutCountingItAgain() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID))
                .thenReturn(inboxOrder("CANCELLED"));
        Mockito.when(orderLifecycleCommands.transitionRestaurantOrder(
                        ORDER_ID, RESTAURANT_ID, OrderStatus.PAID, OrderStatus.CANCELLED, "MERCHANT_REJECTED: Sold out", MERCHANT))
                .thenReturn(unchanged("CANCELLED", "MERCHANT_REJECTED: Out of buns"));

        MerchantOrderDto rejected = service.reject(MERCHANT_CUSTOMER_ID, ORDER_ID, "Sold out");

        Assertions.assertEquals("MERCHANT_REJECTED: Out of buns", rejected.cancelReason());
        Mockito.verifyNoInteractions(metricsService);
    }


    @Test
    void markPreparing_shouldRequireAnAcceptedOrder() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.lockByOrderIdAndRestaurantId(ORDER_ID, RESTAURANT_ID))
                .thenReturn(inboxOrder("ACCEPTED"));
        Mockito.when(orderLifecycleCommands.transitionRestaurantOrder(
                ORDER_ID, RESTAURANT_ID, OrderStatus.ACCEPTED, OrderStatus.PREPARING, null, MERCHANT)).thenReturn(changed("PREPARING", null));

        Assertions.assertEquals("PREPARING", service.markPreparing(MERCHANT_CUSTOMER_ID, ORDER_ID).status());
        Mockito.verifyNoInteractions(metricsService);
    }


    /**
     * PAID reads the queue (earliest deadline first), so a full page leaves out the newest orders instead of the next
     * ones the accept timeout cancels.
     */
    @Test
    void getOrders_whenPaid_shouldReadTheMerchantsRestaurantsQueue() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.findQueueByRestaurantId(RESTAURANT_ID, 50))
                .thenReturn(List.of(inboxOrder("PAID")));

        List<MerchantOrderDto> orders = service.getOrders(MERCHANT_CUSTOMER_ID, "paid", 50);

        Assertions.assertEquals(1, orders.size());
        Assertions.assertEquals(RESTAURANT_ID, orders.get(0).restaurantId());
        Assertions.assertEquals(ORDER_NO, orders.get(0).orderNo());
        Mockito.verify(merchantOrderRepository, Mockito.never()).findPageByRestaurantId(Mockito.anyLong(), Mockito.anyInt());
        Mockito.verify(merchantOrderRepository, Mockito.never())
                .findPageByRestaurantIdAndStatus(Mockito.anyLong(), Mockito.anyString(), Mockito.anyInt());
    }


    /**
     * The account check comes first, outside the transaction. The count is read after the rows, at the default
     * isolation: it can be newer than the page, and REPEATABLE READ would cost three more round trips.
     */
    @Test
    void getOrderPage_shouldReadTheRowsAndThenTheWaitingCountInOneReadOnlyTransaction() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.findQueueByRestaurantId(RESTAURANT_ID, 51))
                .thenReturn(List.of(inboxOrder("PAID")));
        Mockito.when(merchantOrderRepository.countWaiting(RESTAURANT_ID)).thenReturn(7L);

        MerchantOrderPage page = service.getOrderPage(MERCHANT_CUSTOMER_ID, "paid", 50, null);

        Assertions.assertEquals(1, page.orders().size());
        Assertions.assertEquals(7L, page.waitingCount());
        Assertions.assertNull(page.nextCursor());
        InOrder inOrder = Mockito.inOrder(merchantAccountRepository, transactionManager, merchantOrderRepository);
        inOrder.verify(merchantAccountRepository).findByCustomerId(MERCHANT_CUSTOMER_ID);
        inOrder.verify(transactionManager).getTransaction(Mockito.argThat(tx -> tx.isReadOnly()
                && tx.getIsolationLevel() == TransactionDefinition.ISOLATION_DEFAULT));
        inOrder.verify(merchantOrderRepository).findQueueByRestaurantId(RESTAURANT_ID, 51);
        inOrder.verify(merchantOrderRepository).countWaiting(RESTAURANT_ID);
        inOrder.verify(transactionManager).commit(Mockito.any());
    }


    @Test
    void getOrders_whenAnotherStatus_shouldReadTheNewestPageOfThatStatus() {
        bindMerchant();
        Mockito.when(merchantOrderRepository.findPageByRestaurantIdAndStatus(RESTAURANT_ID, "ACCEPTED", 100))
                .thenReturn(List.of(inboxOrder("ACCEPTED")));

        List<MerchantOrderDto> orders = service.getOrders(MERCHANT_CUSTOMER_ID, " Accepted ", 500);

        Assertions.assertEquals("ACCEPTED", orders.get(0).status());
        Mockito.verify(merchantOrderRepository, Mockito.never()).findQueueByRestaurantId(Mockito.anyLong(), Mockito.anyInt());
    }


    private void bindMerchant() {
        Mockito.when(merchantAccountRepository.findByCustomerId(MERCHANT_CUSTOMER_ID))
                .thenReturn(new MerchantAccountEntity(1L, MERCHANT_CUSTOMER_ID, RESTAURANT_ID, true, LocalDateTime.now(), LocalDateTime.now()));
    }


    private MerchantOrderEntity inboxOrder(String status) {
        LocalDateTime paidAt = LocalDateTime.of(2026, 4, 4, 12, 0);
        return new MerchantOrderEntity(
                1L,
                ORDER_ID,
                ORDER_NO,
                RESTAURANT_ID,
                3L,
                status,
                new BigDecimal("10.59"),
                "[{\"id\":1,\"menuItemId\":2,\"restaurantId\":2,\"price\":10.59,\"quantity\":1,\"menuItemName\":\"Whopper Meal\"}]",
                null,
                paidAt,
                paidAt,
                paidAt,
                "USD",
                null
        );
    }


    private RestaurantOrderTransition changed(String status, String cancelReason) {
        return new RestaurantOrderTransition(order(status, cancelReason), true);
    }


    private RestaurantOrderTransition unchanged(String status, String cancelReason) {
        return new RestaurantOrderTransition(order(status, cancelReason), false);
    }


    private OrderDto order(String status, String cancelReason) {
        return new OrderDto(ORDER_ID, Money.of("10.59", "USD"), status, LocalDateTime.of(2026, 4, 4, 12, 0),
                List.of(), RESTAURANT_ID, cancelReason);
    }
}
