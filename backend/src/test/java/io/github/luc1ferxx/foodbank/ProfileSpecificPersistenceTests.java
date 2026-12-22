package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.entity.OrderItemEntity;
import io.github.luc1ferxx.foodbank.money.Money;
import io.github.luc1ferxx.foodbank.repository.OrderItemRepository;
import io.github.luc1ferxx.foodbank.service.H2CartItemQuantityUpdater;
import io.github.luc1ferxx.foodbank.service.PostgresCartItemQuantityUpdater;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;


import java.math.BigDecimal;


@ExtendWith(MockitoExtension.class)
class ProfileSpecificPersistenceTests {

    @Mock
    private OrderItemRepository orderItemRepository;


    @Test
    void postgresCartItemQuantityUpdater_shouldDelegateToAtomicRepositoryUpsert() {
        PostgresCartItemQuantityUpdater updater = new PostgresCartItemQuantityUpdater(orderItemRepository);

        updater.incrementQuantity(1L, 2L, Money.of("4.89", "EUR"));

        Mockito.verify(orderItemRepository).incrementQuantity(1L, 2L, amount("4.89"), "EUR");
    }


    @Test
    void h2CartItemQuantityUpdater_shouldInsertNewItemWithoutPostgresUpsertSql() {
        H2CartItemQuantityUpdater updater = new H2CartItemQuantityUpdater(orderItemRepository);

        updater.incrementQuantity(1L, 2L, Money.of("4.89", "USD"));

        ArgumentCaptor<OrderItemEntity> itemCaptor = ArgumentCaptor.forClass(OrderItemEntity.class);
        Mockito.verify(orderItemRepository).save(itemCaptor.capture());
        OrderItemEntity savedItem = itemCaptor.getValue();
        Assertions.assertNull(savedItem.id());
        Assertions.assertEquals("USD", savedItem.currency());
        Assertions.assertEquals(1L, savedItem.cartId());
        Assertions.assertEquals(2L, savedItem.menuItemId());
        Assertions.assertEquals(amount("4.89").setScale(2), savedItem.price());
        Assertions.assertEquals(1, savedItem.quantity());
        Mockito.verify(orderItemRepository, Mockito.never())
                .incrementQuantity(Mockito.anyLong(), Mockito.anyLong(), Mockito.any(BigDecimal.class), Mockito.anyString());
    }


    @Test
    void h2CartItemQuantityUpdater_shouldUpdateExistingItemWithoutPostgresUpsertSql() {
        H2CartItemQuantityUpdater updater = new H2CartItemQuantityUpdater(orderItemRepository);
        Mockito.when(orderItemRepository.findByCartIdAndMenuItemId(1L, 2L))
                .thenReturn(new OrderItemEntity(3L, 2L, 1L, amount("3.50"), 2, "USD"));

        updater.incrementQuantity(1L, 2L, Money.of("4.89", "USD"));

        ArgumentCaptor<OrderItemEntity> itemCaptor = ArgumentCaptor.forClass(OrderItemEntity.class);
        Mockito.verify(orderItemRepository).save(itemCaptor.capture());
        OrderItemEntity savedItem = itemCaptor.getValue();
        Assertions.assertEquals(3L, savedItem.id());
        Assertions.assertEquals("USD", savedItem.currency());
        Assertions.assertEquals(1L, savedItem.cartId());
        Assertions.assertEquals(2L, savedItem.menuItemId());
        Assertions.assertEquals(amount("4.89").setScale(2), savedItem.price());
        Assertions.assertEquals(3, savedItem.quantity());
        Mockito.verify(orderItemRepository, Mockito.never())
                .incrementQuantity(Mockito.anyLong(), Mockito.anyLong(), Mockito.any(BigDecimal.class), Mockito.anyString());
    }


    private BigDecimal amount(String value) {
        return new BigDecimal(value);
    }
}
