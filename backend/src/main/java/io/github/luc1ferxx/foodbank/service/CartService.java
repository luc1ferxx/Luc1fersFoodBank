package io.github.luc1ferxx.foodbank.service;


import io.github.luc1ferxx.foodbank.entity.CartEntity;
import io.github.luc1ferxx.foodbank.entity.IdempotencyRequestEntity;
import io.github.luc1ferxx.foodbank.entity.MenuItemEntity;
import io.github.luc1ferxx.foodbank.entity.OrderEntity;
import io.github.luc1ferxx.foodbank.entity.OrderHistoryItemEntity;
import io.github.luc1ferxx.foodbank.entity.OrderItemEntity;
import io.github.luc1ferxx.foodbank.entity.OrderPaymentEntity;
import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.exception.ResourceNotFoundException;
import io.github.luc1ferxx.foodbank.fulfilment.AfterCommit;
import io.github.luc1ferxx.foodbank.model.CartDto;
import io.github.luc1ferxx.foodbank.model.OrderActor;
import io.github.luc1ferxx.foodbank.model.OrderDto;
import io.github.luc1ferxx.foodbank.model.OrderHistoryItemDto;
import io.github.luc1ferxx.foodbank.model.OrderItemDto;
import io.github.luc1ferxx.foodbank.model.OrderStatus;
import io.github.luc1ferxx.foodbank.money.Money;
import io.github.luc1ferxx.foodbank.money.MoneyOverflowException;
import io.github.luc1ferxx.foodbank.observability.ApplicationMetricsService;
import io.github.luc1ferxx.foodbank.repository.CartRepository;
import io.github.luc1ferxx.foodbank.repository.IdempotencyRequestRepository;
import io.github.luc1ferxx.foodbank.repository.MenuItemRepository;
import io.github.luc1ferxx.foodbank.repository.OrderHistoryItemRepository;
import io.github.luc1ferxx.foodbank.repository.OrderItemRepository;
import io.github.luc1ferxx.foodbank.repository.OrderPaymentRepository;
import io.github.luc1ferxx.foodbank.repository.OrderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;


import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;


@Service
public class CartService {

    private static final Logger LOGGER = LoggerFactory.getLogger(CartService.class);

    private static final String IDEMPOTENCY_STATUS_PROCESSING = "PROCESSING";
    private static final String IDEMPOTENCY_STATUS_SUCCEEDED = "SUCCEEDED";
    private static final String CART_ADD_SCOPE = "cart:add";

    public static final String CART_CHANGED = "CART_CHANGED";

    public static final String CART_RESTAURANT_CONFLICT = "CART_RESTAURANT_CONFLICT";
    public static final String CART_HAS_MULTIPLE_RESTAURANTS = "CART_HAS_MULTIPLE_RESTAURANTS";
    public static final String CART_TOTAL_TOO_LARGE = "CART_TOTAL_TOO_LARGE";

    private final CartRepository cartRepository;
    private final IdempotencyRequestRepository idempotencyRequestRepository;
    private final IdempotencyRequestInitializer idempotencyRequestInitializer;
    private final MenuItemRepository menuItemRepository;
    private final OrderItemRepository orderItemRepository;
    private final CartItemQuantityUpdater cartItemQuantityUpdater;
    private final OrderRepository orderRepository;
    private final OrderHistoryItemRepository orderHistoryItemRepository;
    private final OrderEventOutboxService orderEventOutboxService;
    private final OrderStatusHistoryService orderStatusHistoryService;
    private final OrderPaymentRepository orderPaymentRepository;
    private final ApplicationMetricsService metricsService;
    private final StockService stockService;


    public CartService(
            CartRepository cartRepository,
            IdempotencyRequestRepository idempotencyRequestRepository,
            IdempotencyRequestInitializer idempotencyRequestInitializer,
            MenuItemRepository menuItemRepository,
            OrderItemRepository orderItemRepository,
            CartItemQuantityUpdater cartItemQuantityUpdater,
            OrderRepository orderRepository,
            OrderHistoryItemRepository orderHistoryItemRepository,
            OrderEventOutboxService orderEventOutboxService,
            OrderStatusHistoryService orderStatusHistoryService,
            OrderPaymentRepository orderPaymentRepository,
            ApplicationMetricsService metricsService,
            StockService stockService
    ) {
        this.cartRepository = cartRepository;
        this.idempotencyRequestRepository = idempotencyRequestRepository;
        this.idempotencyRequestInitializer = idempotencyRequestInitializer;
        this.menuItemRepository = menuItemRepository;
        this.orderItemRepository = orderItemRepository;
        this.cartItemQuantityUpdater = cartItemQuantityUpdater;
        this.orderRepository = orderRepository;
        this.orderHistoryItemRepository = orderHistoryItemRepository;
        this.orderEventOutboxService = orderEventOutboxService;
        this.orderStatusHistoryService = orderStatusHistoryService;
        this.orderPaymentRepository = orderPaymentRepository;
        this.metricsService = metricsService;
        this.stockService = stockService;
    }


    /**
     * A cart only holds items of one restaurant, so that every order goes to exactly one merchant. Adding an item of
     * another restaurant fails with 409 CART_RESTAURANT_CONFLICT. A confirmed switch replaces the old cart lines
     * and inserts the new item in one transaction. Every add takes the cart lock before its idempotency row.
     *
     * <p>For the same reason a cart is single-currency: it takes the currency of its restaurant when its first item is
     * added, and the line keeps the item's price in that currency. There is no separate currency conflict: the
     * restaurant conflict comes first, and a cart whose lines are all of this restaurant is already in its currency.
     *
     * @return the cart after the add, or as it is now for a replay
     */
    @Transactional
    public CartDto addMenuItemToCart(long customerId, long menuItemId) {
        return addMenuItemToCart(customerId, menuItemId, false, CartExpectation.LEGACY, null);
    }


    @Transactional
    public CartDto addMenuItemToCart(
            long customerId, long menuItemId, boolean replaceCart, CartExpectation expected, String idempotencyKey
    ) {
        if (replaceCart && expected.cartId() == null) {
            throw new BadRequestException("Replacing a cart requires its ID and version");
        }
        String key = expected.cartId() == null && idempotencyKey == null
                ? null : IdempotencyKeys.normalize(idempotencyKey);
        CartEntity cart = getRequiredLockedCart(customerId, expected);
        if (key != null) {
            String hash = hashPayload(cart.id() + "|" + expected.version() + "|" + menuItemId + "|" + replaceCart);
            LocalDateTime now = LocalDateTime.now();
            // Recorded as done before the add: the cart lock queues the customer's adds, and a failed one rolls this back.
            if (idempotencyRequestInitializer.insertIfAbsent(
                    customerId, CART_ADD_SCOPE, key, hash, IDEMPOTENCY_STATUS_SUCCEEDED, now, now) == 0) {
                IdempotencyRequestEntity request = idempotencyRequestRepository
                        .lockByCustomerIdAndScopeAndIdempotencyKey(customerId, CART_ADD_SCOPE, key);
                if (request == null || !hash.equals(request.requestHash())) {
                    throw new ConflictException("Idempotency key was already used with a different request");
                }
                // The cart may have changed again. A replay never adds a second unit or clears it.
                return buildCartDto(cart);
            }
        }
        expected.checkVersion(cart);
        MenuItemEntity menuItem = getRequiredMenuItem(menuItemId);
        boolean otherRestaurant = !orderItemRepository.findOtherRestaurantIdsInCart(
                cart.id(), menuItem.restaurantId()).isEmpty();
        if (replaceCart) {
            if (!otherRestaurant) {
                throw new ConflictException(CART_CHANGED, "Review the current cart before switching restaurants.");
            }
            orderItemRepository.deleteByCartId(cart.id());
        } else if (otherRestaurant) {
            throw new ConflictException(
                    CART_RESTAURANT_CONFLICT,
                    "Your cart already has items from another restaurant. Confirm a switch or check out first."
            );
        }
        Money unitPrice = menuItem.unitPrice();
        switchCurrencyOfEmptyCart(cart, unitPrice.currencyCode());
        cartItemQuantityUpdater.incrementQuantity(cart.id(), menuItem.id(), unitPrice);
        return syncCartTotal(cart, unitPrice.currencyCode());
    }


    /**
     * Moves an empty cart to {@code currency}. A cart with lines is already in it, so a mismatch there is a broken
     * invariant, not a client error: the caller has ruled out lines of another restaurant, the lines of this one are in
     * its menu items' currency, which is the restaurant's (composite keys), and a cart line has its cart's currency
     * (another composite key).
     *
     * @throws IllegalStateException when a cart with lines is in another currency than its restaurant
     */
    private void switchCurrencyOfEmptyCart(CartEntity cart, String currency) {
        if (cart.currency().equals(currency)) {
            return;
        }
        if (!orderItemRepository.getAllByCartId(cart.id()).isEmpty()) {
            throw new IllegalStateException("Cart " + cart.id() + " holds lines in " + cart.currency()
                    + " and none of another restaurant, but the restaurant prices in " + currency);
        }
        cartRepository.changeEmptyCartCurrency(cart.id(), currency);
    }


    /**
     * The customer's cart with its lines (GET /cart). One read-only transaction, so the three reads (the cart, its
     * lines, their menu items) share one pooled connection instead of borrowing one each; a replica read when replicas
     * are configured, except within the session's read-your-writes window ({@code sticky-window} after a write it
     * committed, such as a cart change or checkout). The version is read first, in the cart row: an edit that commits
     * before the lines are read leaves an old version next to the new lines, which no write accepts (409 CART_CHANGED),
     * so the reads need no shared snapshot (REPEATABLE READ costs three more round trips).
     */
    @Transactional(readOnly = true)
    public CartDto getCart(Long customerId) {
        return buildCartDto(getRequiredCart(customerId));
    }


    /**
     * {@link #getCart} on the primary, for confirmation after a conflict or a replay. A rejected checkout rolled back,
     * so the ordinary session read-your-writes window may not cover a change from another device.
     */
    @Transactional
    public CartDto getLatestCart(Long customerId) {
        return buildCartDto(getRequiredCart(customerId));
    }


    @Transactional
    public CartDto updateOrderItemQuantity(Long customerId, Long orderItemId, Integer quantity) {
        return updateOrderItemQuantity(customerId, orderItemId, quantity, CartExpectation.LEGACY);
    }


    /** Sets a line's quantity (zero removes the line) and returns the cart after the edit. */
    @Transactional
    public CartDto updateOrderItemQuantity(
            Long customerId, Long orderItemId, Integer quantity, CartExpectation expected
    ) {
        if (quantity == null || quantity < 0) {
            throw new BadRequestException("Quantity must be zero or greater");
        }

        CartEntity cart = getRequiredLockedCart(customerId, expected);
        expected.checkVersion(cart);
        OrderItemEntity orderItem = findOwnedOrderItem(cart.id(), orderItemId);

        if (orderItem == null) {
            if (quantity == 0) {
                return buildCartDto(cart);
            }
            throw new ResourceNotFoundException("Cart item not found");
        }

        if (quantity.equals(orderItem.quantity())) {
            return buildCartDto(cart);
        }
        if (quantity == 0) {
            orderItemRepository.deleteByIdAndCartId(orderItem.id(), cart.id());
        } else {
            OrderItemEntity updatedOrderItem = new OrderItemEntity(
                    orderItem.id(),
                    orderItem.menuItemId(),
                    orderItem.cartId(),
                    orderItem.price(),
                    quantity,
                    orderItem.currency()
            );
            orderItemRepository.save(updatedOrderItem);
        }

        return syncCartTotal(cart, cart.currency());
    }


    /**
     * Empties the customer's cart (DELETE /cart). Takes the cart row lock like every other cart mutation, so it serializes with
     * concurrent adds and checkouts, and recomputes the total from the remaining lines (none). Clearing an empty
     * cart is a no-op, so retries are safe. An account without a cart row (one provisioned without a cart, such as
     * the SQL-seeded demo merchants) has nothing to clear: that is the same success, not a 404.
     */
    @Transactional
    public void clearCart(Long customerId) {
        clearCart(customerId, CartExpectation.LEGACY);
    }


    @Transactional
    public void clearCart(Long customerId, CartExpectation expected) {
        CartEntity cart = cartRepository.lockByCustomerId(customerId);
        expected.checkIdentity(cart);
        if (cart == null) {
            return;
        }
        expected.checkVersion(cart);
        if (orderItemRepository.deleteByCartId(cart.id()) > 0) {
            syncCartTotal(cart, cart.currency());
        }
    }


    @Transactional
    public OrderDto placeOrder(Long customerId, String idempotencyKey, CartExpectation expected) {
        String status = OrderStatus.PLACED.name();
        return checkoutWithIdempotency(customerId, status, idempotencyKey, buildDefaultRequestHash(status), expected);
    }


    @Transactional
    public OrderDto checkoutWithIdempotency(Long customerId, String status, String idempotencyKey) {
        return checkoutWithIdempotency(customerId, status, idempotencyKey, buildDefaultRequestHash(status));
    }


    @Transactional
    public OrderDto checkoutWithIdempotency(Long customerId, String status, String idempotencyKey, String requestHash) {
        return checkoutWithIdempotency(customerId, status, idempotencyKey, requestHash, CartExpectation.LEGACY);
    }


    @Transactional
    public OrderDto checkoutWithIdempotency(
            Long customerId, String status, String idempotencyKey, String requestHash, CartExpectation expected
    ) {
        return recordCheckoutAttempt(customerId, status, () -> {
            String normalizedStatus = normalizeStatus(status);
            String normalizedKey = IdempotencyKeys.normalize(idempotencyKey);
            CartEntity cart = getRequiredLockedCart(customerId, expected);
            // Read once, for the request hash and for the order: the cart row stays locked until the commit and every
            // writer of its lines locks it first, so a second read could only return the same rows.
            List<OrderItemEntity> cartItems = orderItemRepository.getAllByCartId(cart.id());
            // Preserve pre-V17 fingerprints byte for byte. A versioned request binds the version the client saw,
            // including on replay after a successful checkout emptied the cart or another device filled it again.
            String confirmation = expected.version() == null ? requestHash
                    : requestHash + "|cart-version:" + expected.version();
            String effectiveRequestHash = buildCheckoutRequestHash(cart, cartItems, confirmation, normalizedStatus);
            IdempotencyRequestEntity request = claimRequest(
                    customerId, buildScope(normalizedStatus), normalizedKey, effectiveRequestHash);
            if (!request.requestHash().equals(effectiveRequestHash)) {
                if (IDEMPOTENCY_STATUS_SUCCEEDED.equals(request.status()) && request.orderId() != null) {
                    String persistedOrderRequestHash = buildCheckoutRequestHashForOrder(
                            cart.id(), confirmation, normalizedStatus, request.orderId());
                    if (request.requestHash().equals(persistedOrderRequestHash)) {
                        return getRequiredOrderDto(request.orderId());
                    }
                }
                throw new ConflictException("Idempotency key was already used with a different request");
            }
            if (IDEMPOTENCY_STATUS_SUCCEEDED.equals(request.status())) {
                if (request.orderId() == null) {
                    throw new ConflictException("Idempotent checkout completed without a stored order");
                }
                return getRequiredOrderDto(request.orderId());
            }

            // A committed attempt above has precedence. A new attempt must match the locked primary cart,
            // even if the new lines cost exactly the same. Throwing also rolls back this attempt's key.
            expected.checkVersion(cart);
            return checkoutInternal(customerId, cart, cartItems, normalizedStatus, normalizedKey, request.id());
        });
    }


    private IdempotencyRequestEntity claimRequest(long customerId, String scope, String key, String hash) {
        LocalDateTime now = LocalDateTime.now();
        idempotencyRequestInitializer.insertIfAbsent(
                customerId, scope, key, hash, IDEMPOTENCY_STATUS_PROCESSING, now, now);
        IdempotencyRequestEntity request = idempotencyRequestRepository.lockByCustomerIdAndScopeAndIdempotencyKey(
                customerId, scope, key);
        if (request == null) {
            throw new ConflictException("Unable to initialize idempotent cart request");
        }
        return request;
    }


    /**
     * Turns the locked cart into an order. The order total is the exact sum of the line totals (price snapshot times
     * quantity) in the cart's currency, and the order and its items take that currency; a line in another currency
     * would fail the sum ({@link Money#plus}).
     *
     * <p>An order created PAID (the payment checkout, {@link PaymentService}) gets its payment capture recorded in
     * the same transaction ({@link #recordCapture}), so the order and its payment commit or roll back together. A
     * PLACED order has no payment, and an idempotent replay returns the stored order before this method, so an order
     * never gets a second capture.
     *
     * <p>The order takes the stock of its limited items ({@link StockService}) whether it is created PAID or
     * PLACED, since an admin can mark a PLACED order paid. A short item fails the checkout with 409 OUT_OF_STOCK,
     * either early, before anything is written, or when the stock is taken, which rolls everything back.
     *
     * <p>The stock is taken last, after the idempotency record is marked succeeded with the new order: a limited
     * item's row stays locked from its take to the commit, and every statement in between would make the item's other
     * buyers wait longer. A short item rolls the mark back with the rest.
     *
     * @param cartItems            the cart's lines, read while the cart row was locked
     * @param idempotencyRequestId the checkout's idempotency record, locked by the caller
     */
    private OrderDto checkoutInternal(
            Long customerId,
            CartEntity cart,
            List<OrderItemEntity> cartItems,
            String status,
            String idempotencyKey,
            Long idempotencyRequestId
    ) {
        if (cartItems.isEmpty()) {
            throw new BadRequestException("Your cart is empty");
        }

        Map<Long, MenuItemEntity> menuItemsById = getRequiredMenuItemsById(cartItems);
        Long restaurantId = requireSingleRestaurant(menuItemsById);
        stockService.requireInStock(cartItems, menuItemsById);
        Money total = cartTotal(cart.currency(), cartItems);

        LocalDateTime createdAt = LocalDateTime.now();
        OrderStatus initialStatus = OrderStatus.normalizeForCheckout(status);
        OrderEntity savedOrder = orderRepository.save(new OrderEntity(
                null,
                customerId,
                total,
                initialStatus.name(),
                createdAt,
                restaurantId,
                null
        ));
        orderStatusHistoryService.record(
                savedOrder.id(),
                null,
                initialStatus,
                OrderActor.customer(customerId),
                null,
                createdAt
        );
        if (initialStatus == OrderStatus.PAID) {
            recordCapture(savedOrder, total, createdAt);
        }

        List<OrderHistoryItemEntity> orderHistoryItems = new ArrayList<>();
        List<OrderHistoryItemDto> orderHistoryItemDtos = new ArrayList<>();
        for (OrderItemEntity cartItem : cartItems) {
            MenuItemEntity menuItem = menuItemsById.get(cartItem.menuItemId());
            Money unitPrice = cartItem.unitPrice();
            OrderHistoryItemEntity orderHistoryItem = new OrderHistoryItemEntity(
                    null,
                    savedOrder.id(),
                    cartItem.menuItemId(),
                    menuItem.restaurantId(),
                    unitPrice.amount(),
                    cartItem.quantity(),
                    menuItem.name(),
                    menuItem.description(),
                    menuItem.imageUrl(),
                    unitPrice.currencyCode()
            );
            orderHistoryItems.add(orderHistoryItem);
        }

        for (OrderHistoryItemEntity savedItem : orderHistoryItemRepository.saveAll(orderHistoryItems)) {
            orderHistoryItemDtos.add(new OrderHistoryItemDto(savedItem));
        }

        orderEventOutboxService.enqueueOrderEvent(savedOrder, orderHistoryItemDtos, idempotencyKey, savedOrder.createdAt());
        orderItemRepository.deleteByCartId(cart.id());
        Money emptyTotal = Money.zero(total.currency());
        cartRepository.updateTotal(cart.id(), emptyTotal.amount(), emptyTotal.currencyCode());
        idempotencyRequestRepository.markSucceeded(
                idempotencyRequestId, IDEMPOTENCY_STATUS_SUCCEEDED, savedOrder.id(), LocalDateTime.now());
        // Last: every checkout of a limited item waits for its row, which then stays locked only until the commit.
        stockService.reserve(savedOrder.id(), cartItems, menuItemsById);

        return new OrderDto(savedOrder, orderHistoryItemDtos);
    }


    /**
     * Records the capture of the order's total (ADR 0002 D16), which the order's refunds are made against. Payments
     * are simulated: the card was only validated ({@link PaymentService}), and the provider reference is a new
     * {@code SIMPAY-} id.
     */
    private void recordCapture(OrderEntity order, Money total, LocalDateTime capturedAt) {
        orderPaymentRepository.save(new OrderPaymentEntity(
                null,
                order.id(),
                order.customerId(),
                total.amount(),
                total.currencyCode(),
                OrderPaymentEntity.CAPTURED,
                "SIMPAY-" + UUID.randomUUID().toString().replace("-", ""),
                capturedAt
        ));
    }


    /**
     * Carts filled before single-restaurant carts can still mix restaurants; such a cart cannot be checked out as one
     * order, so checkout fails with 409 and leaves the cart untouched for the customer to split.
     */
    private Long requireSingleRestaurant(Map<Long, MenuItemEntity> menuItemsById) {
        List<Long> restaurantIds = menuItemsById.values().stream()
                .map(MenuItemEntity::restaurantId)
                .distinct()
                .toList();
        if (restaurantIds.size() != 1) {
            throw new ConflictException(
                    CART_HAS_MULTIPLE_RESTAURANTS,
                    "Your cart has items from more than one restaurant. Remove the items of all but one restaurant "
                            + "before checking out."
            );
        }
        return restaurantIds.get(0);
    }


    private OrderDto recordCheckoutAttempt(Long customerId, String requestedStatus, Supplier<OrderDto> action) {
        try {
            OrderDto order = action.get();
            // After the commit: it releases the stock rows the checkout took, and until it the checkout can still fail.
            AfterCommit.run(() -> {
                metricsService.recordCheckoutSuccess(order.status());
                LOGGER.info(
                        "Checkout completed: customer_id={}, order_id={}, status={}, total_price={}",
                        customerId,
                        order.id(),
                        order.status(),
                        order.totalPrice()
                );
            });
            return order;
        } catch (RuntimeException ex) {
            metricsService.recordCheckoutFailure(ex.getClass().getSimpleName());
            LOGGER.warn(
                    "Checkout failed: customer_id={}, requested_status={}, reason={}, message={}",
                    customerId,
                    requestedStatus,
                    ex.getClass().getSimpleName(),
                    ex.getMessage()
            );
            throw ex;
        }
    }


    private CartEntity getRequiredCart(Long customerId) {
        CartEntity cart = cartRepository.getByCustomerId(customerId);
        if (cart == null) {
            throw new ResourceNotFoundException("Cart not found");
        }
        return cart;
    }


    private CartEntity getRequiredLockedCart(Long customerId, CartExpectation expected) {
        CartEntity cart = cartRepository.lockByCustomerId(customerId);
        expected.checkIdentity(cart);
        if (cart == null) {
            throw new ResourceNotFoundException("Cart not found");
        }
        return cart;
    }


    private MenuItemEntity getRequiredMenuItem(Long menuItemId) {
        return menuItemRepository.findById(menuItemId)
                .orElseThrow(() -> new ResourceNotFoundException("Menu item not found"));
    }


    private OrderItemEntity findOwnedOrderItem(Long cartId, Long orderItemId) {
        OrderItemEntity orderItem = orderItemRepository.findById(orderItemId).orElse(null);
        if (orderItem == null || !orderItem.cartId().equals(cartId)) {
            return null;
        }
        return orderItem;
    }


    private CartDto buildCartDto(CartEntity cart) {
        return buildCartDto(cart, orderItemRepository.getAllByCartId(cart.id()));
    }


    private CartDto buildCartDto(CartEntity cart, List<OrderItemEntity> orderItems) {
        List<OrderItemDto> orderItemDtos = new ArrayList<>();
        Map<Long, MenuItemEntity> menuItemsById = getRequiredMenuItemsById(orderItems);
        for (OrderItemEntity orderItem : orderItems) {
            MenuItemEntity menuItem = menuItemsById.get(orderItem.menuItemId());
            orderItemDtos.add(new OrderItemDto(orderItem, menuItem));
        }
        return new CartDto(cart, orderItemDtos);
    }


    /**
     * Recomputes the stored cart total from the cart's lines after a change, and returns the changed cart.
     *
     * @param cart the cart as its row was locked: only {@code updateTotal} advances the version, by one
     */
    private CartDto syncCartTotal(CartEntity cart, String currency) {
        List<OrderItemEntity> lines = orderItemRepository.getAllByCartId(cart.id());
        Money total = cartTotal(currency, lines);
        cartRepository.updateTotal(cart.id(), total.amount(), total.currencyCode());
        return buildCartDto(new CartEntity(
                cart.id(), cart.customerId(), total.amount(), total.currencyCode(), cart.cartVersion() + 1), lines);
    }


    /**
     * The exact sum of the line totals in {@code currency}.
     *
     * @throws BadRequestException (CART_TOTAL_TOO_LARGE) when the total exceeds the largest storable amount
     */
    private static Money cartTotal(String currency, List<OrderItemEntity> lines) {
        Money total = Money.zero(currency);
        try {
            for (OrderItemEntity line : lines) {
                total = total.plus(line.lineTotal());
            }
        } catch (MoneyOverflowException ex) {
            throw new BadRequestException(
                    CART_TOTAL_TOO_LARGE,
                    "The cart total would exceed " + Money.MAX_AMOUNT.toPlainString() + " " + currency
                            + ". Lower the quantity."
            );
        }
        return total;
    }


    private Map<Long, MenuItemEntity> getRequiredMenuItemsById(List<OrderItemEntity> orderItems) {
        List<Long> menuItemIds = orderItems.stream()
                .map(OrderItemEntity::menuItemId)
                .distinct()
                .toList();
        if (menuItemIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, MenuItemEntity> menuItemsById = new HashMap<>();
        for (MenuItemEntity menuItem : menuItemRepository.findAllById(menuItemIds)) {
            menuItemsById.put(menuItem.id(), menuItem);
        }
        for (Long menuItemId : menuItemIds) {
            if (!menuItemsById.containsKey(menuItemId)) {
                throw new ResourceNotFoundException("Menu item not found");
            }
        }
        return menuItemsById;
    }


    private OrderDto getRequiredOrderDto(Long orderId) {
        OrderEntity order = orderRepository.findById(orderId)
                .orElseThrow(() -> new ResourceNotFoundException("Order not found"));
        List<OrderHistoryItemEntity> orderItems = orderHistoryItemRepository.findAllByOrderIdOrderByIdAsc(order.id());
        List<OrderHistoryItemDto> itemDtos = new ArrayList<>();
        for (OrderHistoryItemEntity orderItem : orderItems) {
            itemDtos.add(new OrderHistoryItemDto(orderItem));
        }
        return new OrderDto(order, itemDtos);
    }


    private String normalizeStatus(String status) {
        return OrderStatus.normalizeForCheckout(status).name();
    }


    private String buildScope(String status) {
        return "checkout:" + status.toLowerCase();
    }


    private String buildDefaultRequestHash(String status) {
        return "checkout|" + normalizeStatus(status);
    }


    private String buildCheckoutRequestHash(CartEntity cart, List<OrderItemEntity> cartItems, String requestHash, String status) {
        List<CheckoutItemSnapshot> itemSnapshots = cartItems.stream()
                .map(cartItem -> new CheckoutItemSnapshot(cartItem.menuItemId(), cartItem.quantity(), cartItem.price()))
                .toList();
        return buildCheckoutRequestHash(cart.id(), requestHash, status, itemSnapshots);
    }


    private String buildCheckoutRequestHashForOrder(Long cartId, String requestHash, String status, Long orderId) {
        List<CheckoutItemSnapshot> orderItems = orderHistoryItemRepository.findAllByOrderIdOrderByIdAsc(orderId).stream()
                .map(orderItem -> new CheckoutItemSnapshot(orderItem.menuItemId(), orderItem.quantity(), orderItem.price()))
                .toList();
        return buildCheckoutRequestHash(cartId, requestHash, status, orderItems);
    }


    private String buildCheckoutRequestHash(Long cartId, String requestHash, String status, List<CheckoutItemSnapshot> itemSnapshots) {
        List<CheckoutItemSnapshot> sortedItemSnapshots = new ArrayList<>(itemSnapshots);
        sortedItemSnapshots.sort(Comparator
                .comparing(CheckoutItemSnapshot::menuItemId)
                .thenComparing(CheckoutItemSnapshot::quantity)
                .thenComparing(CheckoutItemSnapshot::price));

        StringBuilder normalizedPayload = new StringBuilder()
                .append(status)
                .append('|')
                .append(requestHash)
                .append('|')
                .append(cartId);
        for (CheckoutItemSnapshot itemSnapshot : sortedItemSnapshots) {
            normalizedPayload.append('|')
                    .append(itemSnapshot.menuItemId())
                    .append(':')
                    .append(itemSnapshot.quantity())
                    .append(':')
                    .append(formatAmountForHash(itemSnapshot.price()));
        }

        return hashPayload(normalizedPayload.toString());
    }


    private static String hashPayload(String payload) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }


    private String formatAmountForHash(BigDecimal amount) {
        return amount.stripTrailingZeros().toPlainString();
    }


    private record CheckoutItemSnapshot(Long menuItemId, Integer quantity, BigDecimal price) {
    }
}
