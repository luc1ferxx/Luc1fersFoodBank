package io.github.luc1ferxx.foodbank;

import io.github.luc1ferxx.foodbank.entity.CartEntity;
import io.github.luc1ferxx.foodbank.entity.CustomerEntity;
import io.github.luc1ferxx.foodbank.entity.MenuItemEntity;
import io.github.luc1ferxx.foodbank.entity.OrderEntity;
import io.github.luc1ferxx.foodbank.entity.OrderHistoryItemEntity;
import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.messaging.OrderEventEnvelope;
import io.github.luc1ferxx.foodbank.model.OrderActor;
import io.github.luc1ferxx.foodbank.model.OrderStatus;
import io.github.luc1ferxx.foodbank.repository.CartRepository;
import io.github.luc1ferxx.foodbank.repository.CustomerRepository;
import io.github.luc1ferxx.foodbank.repository.MenuItemRepository;
import io.github.luc1ferxx.foodbank.repository.OrderHistoryItemRepository;
import io.github.luc1ferxx.foodbank.repository.OrderRepository;
import io.github.luc1ferxx.foodbank.service.OrderService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.LocalDateTime;

@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class OrderStatusTransitionIntegrationTests {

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
    private OrderService orderService;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderHistoryItemRepository orderHistoryItemRepository;

    @Autowired
    private CustomerRepository customerRepository;

    @Autowired
    private CartRepository cartRepository;

    @Autowired
    private MenuItemRepository menuItemRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void transitionRestaurantOrder_whenSuccessful_shouldCommitUpdatedOrderAndOutboxEventTogether() throws Exception {
        SeededOrder seededOrder = createPaidOrderWithHistory();

        orderService.transitionRestaurantOrder(seededOrder.orderId(), seededOrder.restaurantId(),
                OrderStatus.PAID, OrderStatus.ACCEPTED, null, OrderActor.system());

        OrderEntity updatedOrder = orderRepository.findById(seededOrder.orderId()).orElseThrow();
        Assertions.assertEquals("ACCEPTED", updatedOrder.status());

        Assertions.assertEquals(1, countOrderHistoryItemsForOrder(seededOrder.orderId()));
        String payload = latestOutboxPayloadForOrder(seededOrder.orderId());
        Assertions.assertNotNull(payload);

        OrderEventEnvelope envelope = objectMapper.readValue(payload, OrderEventEnvelope.class);
        Assertions.assertEquals("order.accepted", envelope.eventType());
        Assertions.assertEquals(seededOrder.orderId(), envelope.aggregateId());
        Assertions.assertEquals("ACCEPTED", envelope.data().status());
        Assertions.assertEquals(1, envelope.data().items().size());
    }

    @Test
    void idempotentCancelOrder_whenInvalid_shouldRejectStateChangeWithoutOutboxSideEffects() {
        SeededOrder seededOrder = createCompletedOrderWithHistory();

        Assertions.assertThrows(
                ConflictException.class,
                () -> orderService.idempotentCancelOrder(
                        seededOrder.customerId(), seededOrder.orderId(), "invalid-cancel-key")
        );

        OrderEntity unchangedOrder = orderRepository.findById(seededOrder.orderId()).orElseThrow();
        Assertions.assertEquals("COMPLETED", unchangedOrder.status());
        Assertions.assertEquals(1, countOrderHistoryItemsForOrder(seededOrder.orderId()));
        Assertions.assertEquals(0, countOutboxEventsForOrder(seededOrder.orderId()));
    }

    private SeededOrder createPaidOrderWithHistory() {
        return createOrderWithHistory("PAID");
    }

    private SeededOrder createCompletedOrderWithHistory() {
        return createOrderWithHistory("COMPLETED");
    }

    private SeededOrder createOrderWithHistory(String status) {
        long suffix = System.nanoTime();
        LocalDateTime now = LocalDateTime.now();
        CustomerEntity customer = customerRepository.save(new CustomerEntity(
                null,
                "status-" + suffix + "@example.com",
                "{noop}demo123",
                true,
                "Status",
                "Test",
                "ACTIVE",
                true,
                0,
                null,
                null,
                now,
                now
        ));
        cartRepository.save(new CartEntity(null, customer.id(), BigDecimal.ZERO, "USD"));
        MenuItemEntity menuItem = menuItemRepository.findById(1L).orElseThrow();
        OrderEntity order = orderRepository.save(new OrderEntity(
                null, customer.id(), menuItem.unitPrice(), status, now, menuItem.restaurantId(), null));
        orderHistoryItemRepository.save(new OrderHistoryItemEntity(
                null,
                order.id(),
                menuItem.id(),
                menuItem.restaurantId(),
                menuItem.price(),
                1,
                menuItem.name(),
                menuItem.description(),
                menuItem.imageUrl(),
                "USD"
        ));
        return new SeededOrder(customer.id(), order.id(), order.restaurantId());
    }

    private long countOrderHistoryItemsForOrder(Long orderId) {
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM order_history_items WHERE order_id = ?",
                Long.class,
                orderId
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

    private String latestOutboxPayloadForOrder(Long orderId) {
        return jdbcTemplate.query(
                "SELECT payload FROM outbox_events WHERE aggregate_type = 'ORDER' AND aggregate_id = ? ORDER BY id DESC LIMIT 1",
                rs -> rs.next() ? rs.getString(1) : null,
                orderId
        );
    }

    private record SeededOrder(Long customerId, Long orderId, Long restaurantId) {
    }
}
