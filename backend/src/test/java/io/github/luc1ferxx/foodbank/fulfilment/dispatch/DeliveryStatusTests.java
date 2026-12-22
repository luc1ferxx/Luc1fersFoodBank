package io.github.luc1ferxx.foodbank.fulfilment.dispatch;


import io.github.luc1ferxx.foodbank.fulfilment.FulfilmentEvents;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;


import java.util.ArrayList;
import java.util.List;
import java.util.Map;


/**
 * Which statuses hold a rider (and so count towards the rider's load, ADR 0002 invariant I20) and the event type of
 * each status; DeliveryStateMachineTests has the transitions.
 */
class DeliveryStatusTests {

    private static final List<DeliveryStatus> STATUSES = List.of(DeliveryStatus.values());


    @Test
    void holdsRider_shouldBeTrueOnlyWhileTheDeliveryIsOpen() {
        Map<DeliveryStatus, Boolean> expected = Map.of(
                DeliveryStatus.ASSIGNED, true,
                DeliveryStatus.PICKED_UP, true,
                DeliveryStatus.DELIVERED, false,
                DeliveryStatus.CANCELLED, false
        );

        for (DeliveryStatus status : STATUSES) {
            Assertions.assertEquals(expected.get(status), status.holdsRider(), status.name());
        }
    }


    @Test
    void holdsRider_shouldBeExactlyTheStatusesThatCanBeCancelled() {
        // The order.cancelled consumer cancels a delivery when it holds a rider; the machine must allow exactly those.
        for (DeliveryStatus status : STATUSES) {
            Assertions.assertEquals(
                    status.holdsRider(),
                    DeliveryStateMachine.DEFINITION.canMove(status, DeliveryStatus.CANCELLED),
                    status.name()
            );
        }
    }


    @Test
    void everyEdge_shouldStartFromAStatusThatHoldsTheRider() {
        // So "the target releases the rider" (today's load rule) and "the delivery leaves a status that holds the
        // rider" (ADR 0002 section 4.2) release the rider on the same three edges.
        List<String> releasing = new ArrayList<>();
        for (DeliveryStatus from : STATUSES) {
            for (DeliveryStatus to : DeliveryStateMachine.DEFINITION.targets(from)) {
                Assertions.assertTrue(from.holdsRider(), from + " -> " + to);
                if (!to.holdsRider()) {
                    releasing.add(from + " -> " + to);
                }
            }
        }

        Assertions.assertEquals(
                List.of("ASSIGNED -> CANCELLED", "PICKED_UP -> DELIVERED", "PICKED_UP -> CANCELLED"),
                releasing
        );
    }


    @Test
    void eventType_shouldBeTheFulfilmentEventOfEachStatus() {
        Map<DeliveryStatus, String> expected = Map.of(
                DeliveryStatus.ASSIGNED, FulfilmentEvents.DELIVERY_ASSIGNED,
                DeliveryStatus.PICKED_UP, FulfilmentEvents.DELIVERY_PICKED_UP,
                DeliveryStatus.DELIVERED, FulfilmentEvents.DELIVERY_DELIVERED,
                DeliveryStatus.CANCELLED, FulfilmentEvents.DELIVERY_CANCELLED
        );

        for (DeliveryStatus status : STATUSES) {
            Assertions.assertEquals(expected.get(status), status.eventType(), status.name());
        }
        Assertions.assertEquals(
                List.of("delivery.assigned", "delivery.picked_up", "delivery.delivered", "delivery.cancelled"),
                STATUSES.stream().map(DeliveryStatus::eventType).toList()
        );
        // delivery.reassigned belongs to no status: a reassignment keeps the delivery's status.
        Assertions.assertTrue(STATUSES.stream().noneMatch(
                status -> FulfilmentEvents.DELIVERY_REASSIGNED.equals(status.eventType())));
    }
}
