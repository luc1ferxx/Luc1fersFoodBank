package io.github.luc1ferxx.foodbank.push;


import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;


import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;


/**
 * The keepalive tick (a comment to every stream), the re-check of the staff streams and the shutdown, called directly
 * instead of waiting for the "push-keepalive" and "push-access-check" threads; one test runs them on those threads,
 * with a re-check that hangs.
 */
class PushStreamHousekeepingTests {

    private PushStreamRegistry registry;
    private PushStreamHousekeeping housekeeping;


    @BeforeEach
    void setUp() {
        registry = new PushStreamRegistry(10, 5, new PushMetrics(new SimpleMeterRegistry()));
        housekeeping = new PushStreamHousekeeping(registry, Duration.ofHours(1), Duration.ofMinutes(30));
    }


    @Test
    void tickAndCheck_shouldKeepEveryStreamAliveAndCloseADeactivatedMerchantsWithForbidden() {
        RecordingChannel customer = RecordingChannel.open(registry, 1L, PushRecipient.customer(1L));
        AtomicBoolean merchantActive = new AtomicBoolean(true);
        AtomicInteger checks = new AtomicInteger();
        RecordingChannel merchant = open(2L, () -> {
            checks.incrementAndGet();
            return merchantActive.get();
        }, PushRecipient.customer(2L), PushRecipient.restaurant(5L));

        housekeeping.tick();

        Assertions.assertEquals(List.of(":keepalive\n\n"), customer.frames());
        Assertions.assertEquals(List.of(":keepalive\n\n"), merchant.frames());
        Assertions.assertEquals(0, checks.get(), "the keepalives check nothing");

        housekeeping.checkAccess();

        Assertions.assertEquals(1, checks.get(), "only the staff stream is re-checked");
        Assertions.assertEquals(List.of(":keepalive\n\n"), merchant.frames());

        merchantActive.set(false);
        housekeeping.tick();
        housekeeping.checkAccess();

        Assertions.assertEquals(List.of(":keepalive\n\n", ":keepalive\n\n", "event: forbidden\ndata: {}\n\n"),
                merchant.frames());
        Assertions.assertTrue(merchant.isCompleted());
        Assertions.assertEquals(1, registry.size());
        Assertions.assertEquals(0, registry.deliver(PushRecipient.restaurant(5L), PushTopic.MERCHANT_ORDERS));
        Assertions.assertFalse(customer.isCompleted());
    }


    @Test
    void checkAccess_whenTheCheckFails_shouldKeepTheStream() {
        RecordingChannel rider = open(3L, () -> {
            throw new DataAccessResourceFailureException("database unreachable");
        }, PushRecipient.customer(3L), PushRecipient.rider(9L));

        housekeeping.checkAccess();

        Assertions.assertEquals(List.of(), rider.frames());
        Assertions.assertFalse(rider.isCompleted());
        Assertions.assertEquals(1, registry.size());
    }


    /**
     * A re-check that hangs (the database does not answer) holds only its own thread: the keepalives keep coming, and
     * stopping interrupts the check.
     */
    @Test
    void start_whileAReCheckHangs_shouldKeepWritingTheKeepalives() throws InterruptedException {
        PushStreamHousekeeping running = new PushStreamHousekeeping(
                registry, Duration.ofMillis(20), Duration.ofMinutes(30));
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        open(2L, () -> {
            checking.countDown();
            try {
                released.await();
            } catch (InterruptedException ex) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return true;
        }, PushRecipient.customer(2L), PushRecipient.restaurant(5L));
        running.start();
        try {
            Assertions.assertTrue(checking.await(5, TimeUnit.SECONDS), "the merchant's stream is being re-checked");
            // Opened while the check hangs, so every frame it gets comes while the check hangs.
            RecordingChannel customer = RecordingChannel.open(registry, 1L, PushRecipient.customer(1L));
            AtomicInteger keepalives = new AtomicInteger();

            customer.awaitFrame(frame -> SseFrames.KEEPALIVE.equals(frame) && keepalives.incrementAndGet() == 3,
                    Duration.ofSeconds(1));
        } finally {
            running.stop();
            released.countDown();
        }
        Assertions.assertTrue(interrupted.await(5, TimeUnit.SECONDS), "stop() interrupted the hung check");
    }


    @Test
    void tick_shouldDropAStreamWhoseClientWentAway() {
        RecordingChannel gone = RecordingChannel.open(registry, 1L, PushRecipient.customer(1L));
        gone.failWrites();

        housekeeping.tick();

        Assertions.assertEquals(0, registry.size());
    }


    @Test
    void tick_shouldDropAStreamThatOutlivedItsTimeoutByAnInterval() {
        AtomicLong now = new AtomicLong(System.nanoTime());
        PushStreamHousekeeping clocked = new PushStreamHousekeeping(
                registry, Duration.ofSeconds(25), Duration.ofMinutes(30), now::get);
        RecordingChannel stuck = RecordingChannel.open(registry, 1L, PushRecipient.customer(1L));

        now.addAndGet(Duration.ofMinutes(30).toNanos());
        clocked.tick();
        Assertions.assertEquals(List.of(":keepalive\n\n"), stuck.frames(), "within its timeout and one interval");

        now.addAndGet(Duration.ofSeconds(26).toNanos());
        clocked.tick();
        Assertions.assertTrue(stuck.isCompleted());
        Assertions.assertEquals(0, registry.size());
    }


    @Test
    void stop_shouldCompleteTheOpenStreamsAndRefuseNewOnesUntilStartedAgain() {
        housekeeping.start();
        RecordingChannel open = RecordingChannel.open(registry, 1L, PushRecipient.customer(1L));

        housekeeping.stop();

        Assertions.assertFalse(housekeeping.isRunning());
        Assertions.assertTrue(open.isCompleted());
        Assertions.assertEquals(PushStreamRegistry.Registration.CLOSED, registry.register(new PushStream(
                2L, Set.of(PushRecipient.customer(2L)), PushStream.AccessCheck.ALWAYS, new RecordingChannel())));

        housekeeping.start();
        Assertions.assertTrue(housekeeping.isRunning());
        RecordingChannel.open(registry, 2L, PushRecipient.customer(2L));
        housekeeping.stop();
    }


    private RecordingChannel open(long userId, PushStream.AccessCheck check, PushRecipient... recipients) {
        RecordingChannel channel = new RecordingChannel();
        Assertions.assertEquals(PushStreamRegistry.Registration.REGISTERED,
                registry.register(new PushStream(userId, Set.of(recipients), check, channel)));
        return channel;
    }
}
