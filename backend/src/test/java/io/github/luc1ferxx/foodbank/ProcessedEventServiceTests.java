package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.messaging.AfterSalesEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.DeliveryEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.EventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.MerchantEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.OrderEventEnvelope;
import io.github.luc1ferxx.foodbank.repository.ProcessedEventRepository;
import io.github.luc1ferxx.foodbank.service.ProcessedEventService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;


import java.time.LocalDateTime;
import java.util.List;


/**
 * What the consumers' duplicate check stores and refuses, for the event of every topic.
 * AbstractProcessedEventDedupIntegrationTests runs its statement on the databases.
 */
@ExtendWith(MockitoExtension.class)
class ProcessedEventServiceTests {

    private static final String CONSUMER = "some-consumer";

    @Mock
    private ProcessedEventRepository processedEventRepository;

    private ProcessedEventService service;


    @BeforeEach
    void setUp() {
        service = new ProcessedEventService(processedEventRepository);
    }


    @Test
    void anEvent_shouldBeStoredWithItsOwnFieldsUnderItsIdAndCountOnce() {
        for (EventEnvelope event : oneEventOfEachTopic("evt-1")) {
            Mockito.when(processedEventRepository.insertIfAbsent(
                    Mockito.eq(CONSUMER),
                    Mockito.eq("evt-1"),
                    Mockito.eq("evt-1"),
                    Mockito.eq(event.eventType()),
                    Mockito.eq(event.aggregateType()),
                    Mockito.eq(event.aggregateId()),
                    Mockito.any(LocalDateTime.class)))
                    .thenReturn(1, 0);

            Assertions.assertTrue(service.markIfUnseen(CONSUMER, event));
            Assertions.assertFalse(service.markIfUnseen(CONSUMER, event));
        }
    }


    @Test
    void aMissingEvent_shouldBeRefused() {
        IllegalArgumentException refused = Assertions.assertThrows(IllegalArgumentException.class,
                () -> service.markIfUnseen(CONSUMER, null));

        Assertions.assertEquals("Event envelope is required", refused.getMessage());
        Mockito.verifyNoInteractions(processedEventRepository);
    }


    @Test
    void anEventWithoutAnId_shouldBeRefused() {
        for (String eventId : new String[]{null, "", "  "}) {
            for (EventEnvelope event : oneEventOfEachTopic(eventId)) {
                IllegalArgumentException refused = Assertions.assertThrows(IllegalArgumentException.class,
                        () -> service.markIfUnseen(CONSUMER, event));

                Assertions.assertEquals("Event id is required", refused.getMessage());
            }
        }
        Mockito.verifyNoInteractions(processedEventRepository);
    }


    private static List<EventEnvelope> oneEventOfEachTopic(String eventId) {
        LocalDateTime at = LocalDateTime.of(2026, 4, 4, 12, 30);
        return List.of(
                new OrderEventEnvelope(
                        eventId, 1, "order.paid", "ORDER", 10L, at, "trace-1", "key-1", null),
                new DeliveryEventEnvelope(
                        eventId, 1, "delivery.delivered", "DELIVERY", 7L, at, "trace-1", "key-1", null),
                new MerchantEventEnvelope(
                        eventId, 1, "merchant.order_received", "MERCHANT_ORDER", 11L, at, "trace-1", "key-1", null),
                new AfterSalesEventEnvelope(
                        eventId, 1, "aftersales.case_opened", "AFTER_SALES_CASE", 501L, at, "trace-1", "key-1", null)
        );
    }
}
