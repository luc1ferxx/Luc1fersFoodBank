package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.fulfilment.FulfilmentEvents;
import io.github.luc1ferxx.foodbank.model.OrderStatus;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;


import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;


/**
 * The statuses checkout may create and the event type of each status; OrderStateMachineTests has the transitions.
 */
class OrderStatusTests {

    private static final List<OrderStatus> STATUSES = List.of(OrderStatus.values());


    @Test
    void normalizeForCheckout_shouldOnlyCreatePlacedOrPaidOrders() {
        Set<OrderStatus> creatable = EnumSet.noneOf(OrderStatus.class);
        for (OrderStatus status : STATUSES) {
            try {
                creatable.add(OrderStatus.normalizeForCheckout(status.name()));
            } catch (BadRequestException ex) {
                Assertions.assertEquals(BadRequestException.DEFAULT_CODE, ex.getCode());
                Assertions.assertEquals("Checkout can only create PLACED or PAID orders", ex.getMessage());
            }
        }

        Assertions.assertEquals(EnumSet.of(OrderStatus.PLACED, OrderStatus.PAID), creatable);
    }


    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "null", textBlock = """
            null      | PLACED
            ''        | PLACED
            '   '     | PLACED
            placed    | PLACED
            ' paid '  | PAID
            Paid      | PAID
            """)
    void normalizeForCheckout_shouldDefaultToPlacedAndIgnoreCaseAndBlanks(String requested, OrderStatus expected) {
        Assertions.assertEquals(expected, OrderStatus.normalizeForCheckout(requested));
    }


    @ParameterizedTest
    @ValueSource(strings = {"SHIPPED", "refunded"})
    void normalizeForCheckout_shouldRefuseAnUnknownStatusWithItsName(String requested) {
        BadRequestException badRequest = Assertions.assertThrows(
                BadRequestException.class,
                () -> OrderStatus.normalizeForCheckout(requested)
        );

        Assertions.assertEquals("Unsupported order status: " + requested, badRequest.getMessage());
    }


    @Test
    void eventType_shouldBeTheFulfilmentEventOfEachStatus() {
        Map<OrderStatus, String> expected = Map.of(
                OrderStatus.PLACED, FulfilmentEvents.ORDER_CREATED,
                OrderStatus.PAID, FulfilmentEvents.ORDER_PAID,
                OrderStatus.ACCEPTED, FulfilmentEvents.ORDER_ACCEPTED,
                OrderStatus.PREPARING, FulfilmentEvents.ORDER_PREPARING,
                OrderStatus.COMPLETED, FulfilmentEvents.ORDER_COMPLETED,
                OrderStatus.CANCELLED, FulfilmentEvents.ORDER_CANCELLED
        );

        for (OrderStatus status : STATUSES) {
            Assertions.assertEquals(expected.get(status), status.eventType(), status.name());
        }
        Assertions.assertEquals(
                List.of("order.created", "order.paid", "order.accepted", "order.preparing", "order.completed", "order.cancelled"),
                STATUSES.stream().map(OrderStatus::eventType).toList()
        );
    }
}
