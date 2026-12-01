package io.github.luc1ferxx.foodbank.push;


import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.springframework.transaction.support.TransactionTemplate;


import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;


/**
 * {@link PushSignals#publish}: after the commit of the writer's transaction, nothing for a rollback, at once outside a
 * transaction, and never an exception for the writer. With a delay (read replicas configured), that long after the
 * commit, on the "push-delay" thread, which holds at most {@link PushWorker#QUEUE_CAPACITY} waiting signals.
 */
class PushSignalsTests {

    private static final PushRecipient RESTAURANT = PushRecipient.restaurant(2L);
    private static final Duration DELAY = Duration.ofMillis(300);

    private final List<String> sent = new ArrayList<>();
    private SimpleMeterRegistry meters;
    private PushSignals signals;
    private TransactionTemplate transactions;


    @BeforeEach
    void setUp() {
        meters = new SimpleMeterRegistry();
        signals = new PushSignals((recipient, topic) -> sent.add(recipient + " " + topic.wireName()),
                new PushMetrics(meters));
        transactions = new TransactionTemplate(new ResourcelessTransactionManager());
    }


    @AfterEach
    void tearDown() {
        signals.destroy();
    }


    @Test
    void publishInATransaction_shouldSendOnlyAfterTheCommit() {
        transactions.executeWithoutResult(status -> {
            signals.publish(RESTAURANT, PushTopic.MERCHANT_ORDERS);
            signals.publish(PushRecipient.rider(4L), PushTopic.RIDER_DELIVERIES);
            Assertions.assertTrue(sent.isEmpty(), "nothing before the commit");
        });

        Assertions.assertEquals(List.of("restaurant:2 merchant.orders", "rider:4 rider.deliveries"), sent);
        Assertions.assertEquals(1.0, signalCount("merchant.orders"));
        Assertions.assertEquals(1.0, signalCount("rider.deliveries"));
    }


    @Test
    void publishInATransactionThatRollsBack_shouldSendNothing() {
        transactions.executeWithoutResult(status -> {
            signals.publish(RESTAURANT, PushTopic.MERCHANT_ORDERS);
            status.setRollbackOnly();
        });
        Assertions.assertThrows(IllegalStateException.class, () -> transactions.executeWithoutResult(status -> {
            signals.publish(RESTAURANT, PushTopic.MERCHANT_AFTER_SALES);
            throw new IllegalStateException("the writer failed");
        }));

        Assertions.assertTrue(sent.isEmpty());
        Assertions.assertEquals(0.0, signalCount("merchant.orders"));
        Assertions.assertEquals(0.0, signalCount("merchant.after_sales"));
    }


    @Test
    void publishOutsideATransaction_shouldSendAtOnce() {
        signals.publish(PushRecipient.customer(3L), PushTopic.NOTIFICATIONS);

        Assertions.assertEquals(List.of("customer:3 notifications"), sent);
    }


    @Test
    void aFanoutThatThrows_shouldNeitherFailTheWriterNorItsCommit() {
        PushSignals failing = new PushSignals((recipient, topic) -> {
            throw new IllegalStateException("Redis is gone");
        }, new PushMetrics(meters));

        String result = Assertions.assertDoesNotThrow(() -> transactions.execute(status -> {
            failing.publish(RESTAURANT, PushTopic.MERCHANT_ORDERS);
            return "committed";
        }));

        Assertions.assertEquals("committed", result);
        Assertions.assertEquals(1.0, publishFailures());
    }


    @Test
    void withADelay_aSignalShouldGoOutThatLongAfterTheCommit_notAtIt() throws InterruptedException {
        BlockingQueue<Sent> delivered = new LinkedBlockingQueue<>();
        PushSignals delayed = new PushSignals((recipient, topic) ->
                delivered.add(new Sent(recipient + " " + topic.wireName(), System.nanoTime())),
                new PushMetrics(meters), DELAY);
        try {
            long beforeTheCommit = System.nanoTime();
            transactions.executeWithoutResult(status -> delayed.publish(RESTAURANT, PushTopic.MERCHANT_ORDERS));

            Sent sent = delivered.poll(10, TimeUnit.SECONDS);
            Assertions.assertNotNull(sent, "the signal went out");
            Assertions.assertEquals("restaurant:2 merchant.orders", sent.signal());
            long afterMillis = (sent.atNanos() - beforeTheCommit) / 1_000_000;
            Assertions.assertTrue(afterMillis >= DELAY.toMillis(), "sent " + afterMillis + "ms after the commit");
            Assertions.assertEquals(1.0, signalCount("merchant.orders"));
        } finally {
            delayed.destroy();
        }
    }


    @Test
    void withADelay_aSignalOverTheQueueCapacity_shouldBeDroppedAndCounted() {
        PushSignals delayed = new PushSignals((recipient, topic) -> { }, new PushMetrics(meters), Duration.ofHours(1));
        try {
            for (int i = 0; i < PushWorker.QUEUE_CAPACITY; i++) {
                delayed.publish(RESTAURANT, PushTopic.MERCHANT_ORDERS);
            }
            Assertions.assertEquals(0.0, publishFailures());

            Assertions.assertDoesNotThrow(() -> delayed.publish(RESTAURANT, PushTopic.MERCHANT_ORDERS));
            Assertions.assertEquals(1.0, publishFailures());
            Assertions.assertEquals(0.0, signalCount("merchant.orders"), "the others still wait");
        } finally {
            delayed.destroy();
        }
    }


    @Test
    void withADelay_aSignalAfterTheShutdown_shouldBeDroppedAndCounted() {
        PushSignals delayed = new PushSignals((recipient, topic) -> { }, new PushMetrics(meters), DELAY);
        delayed.destroy();

        Assertions.assertDoesNotThrow(() -> transactions.executeWithoutResult(status ->
                delayed.publish(RESTAURANT, PushTopic.MERCHANT_ORDERS)));
        Assertions.assertEquals(1.0, publishFailures());
        Assertions.assertEquals(0.0, signalCount("merchant.orders"));
    }


    private double publishFailures() {
        return meters.get(PushMetrics.PUBLISH_FAILURES).counter().count();
    }


    private double signalCount(String topic) {
        return meters.get(PushMetrics.SIGNALS).tag("topic", topic).counter().count();
    }


    /**
     * A signal as the fan-out got it, and when.
     */
    private record Sent(String signal, long atNanos) {
    }


    /**
     * A transaction manager without a resource: enough for Spring's transaction synchronization.
     */
    private static final class ResourcelessTransactionManager extends AbstractPlatformTransactionManager {

        private static final long serialVersionUID = 1L;


        @Override
        protected Object doGetTransaction() {
            return new Object();
        }


        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }


        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }


        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }
}
