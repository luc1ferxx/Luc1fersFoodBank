package io.github.luc1ferxx.foodbank.security;


import io.github.luc1ferxx.foodbank.exception.PasswordHashingBusyException;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.security.crypto.password.PasswordEncoder;


import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;


/**
 * The encoder on its own, around a delegate the test controls. Every wait has a timeout, so a broken encoder fails a
 * test instead of hanging it.
 */
class OffCarrierPasswordEncoderTests {

    private static final long WAIT_SECONDS = 10;


    @Test
    void workerLimit_shouldDefaultToOnePerCpuAndOnlyReduceConcurrency() {
        Assertions.assertEquals(15, OffCarrierPasswordEncoder.workers(0, 15));
        Assertions.assertEquals(8, OffCarrierPasswordEncoder.workers(8, 15));
        Assertions.assertEquals(2, OffCarrierPasswordEncoder.workers(8, 2));
        Assertions.assertThrows(IllegalArgumentException.class, () -> OffCarrierPasswordEncoder.workers(-1, 2));
    }


    @Test
    void aCallFromAVirtualThread_shouldHashOnAPlatformThreadOfThePool() throws Exception {
        List<Thread> hashedOn = new CopyOnWriteArrayList<>();
        PasswordEncoder delegate = Mockito.mock(PasswordEncoder.class);
        Mockito.when(delegate.encode("secret")).thenAnswer(call -> {
            hashedOn.add(Thread.currentThread());
            return "hash";
        });
        Mockito.when(delegate.matches("secret", "hash")).thenAnswer(call -> {
            hashedOn.add(Thread.currentThread());
            return true;
        });

        try (OffCarrierPasswordEncoder encoder = new OffCarrierPasswordEncoder(delegate, 2, 2);
             ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            Assertions.assertEquals("hash",
                    requests.submit(() -> encoder.encode("secret")).get(WAIT_SECONDS, TimeUnit.SECONDS));
            Assertions.assertTrue(
                    requests.submit(() -> encoder.matches("secret", "hash")).get(WAIT_SECONDS, TimeUnit.SECONDS));
            Assertions.assertFalse(
                    requests.submit(() -> encoder.matches("wrong", "hash")).get(WAIT_SECONDS, TimeUnit.SECONDS));
        }

        Assertions.assertEquals(2, hashedOn.size());
        for (Thread thread : hashedOn) {
            Assertions.assertFalse(thread.isVirtual(), thread::toString);
            Assertions.assertTrue(thread.isDaemon(), thread::toString);
            Assertions.assertTrue(thread.getName().startsWith("password-hash-"), thread::getName);
        }
    }


    /**
     * Twice as many virtual threads as there are carriers each wait for a check, and the delegate holds every check
     * until all of them have started. A caller that kept its carrier while it waited (a pinned park, for which JDK 21
     * adds no carrier) would keep the other half from ever asking.
     */
    @Test
    void callersWaitingForAHash_shouldNotKeepTheirCarriers() throws Exception {
        int callers = 2 * Runtime.getRuntime().availableProcessors();
        CountDownLatch allHashing = new CountDownLatch(callers);
        PasswordEncoder delegate = Mockito.mock(PasswordEncoder.class);
        Mockito.when(delegate.matches(Mockito.any(), Mockito.any())).thenAnswer(call -> {
            allHashing.countDown();
            return allHashing.await(WAIT_SECONDS, TimeUnit.SECONDS);
        });

        try (OffCarrierPasswordEncoder encoder = new OffCarrierPasswordEncoder(delegate, callers, 1);
             ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Boolean>> checks = new ArrayList<>();
            for (int caller = 0; caller < callers; caller++) {
                checks.add(requests.submit(() -> encoder.matches("secret", "hash")));
            }
            for (Future<Boolean> check : checks) {
                Assertions.assertTrue(check.get(2 * WAIT_SECONDS, TimeUnit.SECONDS),
                        "not every caller got to ask while the others waited");
            }
        }
    }


    /**
     * One thread and one place in the queue. Of two more calls made while the first still hashes, one takes that
     * place and the other is refused without waiting for it.
     */
    @Test
    void aCall_whileEveryThreadHashesAndTheQueueIsFull_shouldBeRefusedAtOnce() throws Exception {
        CountDownLatch hashing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        PasswordEncoder delegate = Mockito.mock(PasswordEncoder.class);
        Mockito.when(delegate.matches(Mockito.any(), Mockito.any())).thenAnswer(call -> {
            hashing.countDown();
            return release.await(WAIT_SECONDS, TimeUnit.SECONDS);
        });

        try (OffCarrierPasswordEncoder encoder = new OffCarrierPasswordEncoder(delegate, 1, 1);
             ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Boolean> first = requests.submit(() -> encoder.matches("first", "hash"));
            Assertions.assertTrue(hashing.await(WAIT_SECONDS, TimeUnit.SECONDS));
            CompletionService<Boolean> next = new ExecutorCompletionService<>(requests);
            next.submit(() -> encoder.matches("second", "hash"));
            next.submit(() -> encoder.matches("third", "hash"));

            Future<Boolean> refused = next.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            Assertions.assertNotNull(refused, "no call was refused while the thread and the queue were taken");
            ExecutionException refusal = Assertions.assertThrows(ExecutionException.class, refused::get);
            Assertions.assertInstanceOf(PasswordHashingBusyException.class, refusal.getCause());
            Assertions.assertFalse(first.isDone(), "the refusal waited for the first check");

            release.countDown();
            Assertions.assertTrue(first.get(WAIT_SECONDS, TimeUnit.SECONDS));
            Future<Boolean> queued = next.poll(WAIT_SECONDS, TimeUnit.SECONDS);
            Assertions.assertNotNull(queued, "the queued check never ran");
            Assertions.assertTrue(queued.get());
        }
    }


    /**
     * Every thread hashing and every place in the queue taken: one more call is refused and counted, and the gauges
     * read the busy threads and the full queue. Two threads and three places, so no gauge can pass reading the other.
     */
    @Test
    void theMeters_shouldShowEveryThreadBusyTheQueueFullAndTheRefusal() throws Exception {
        int threads = 2;
        int queueCapacity = 3;
        CountDownLatch hashing = new CountDownLatch(threads);
        CountDownLatch release = new CountDownLatch(1);
        PasswordEncoder delegate = Mockito.mock(PasswordEncoder.class);
        Mockito.when(delegate.matches(Mockito.any(), Mockito.any())).thenAnswer(call -> {
            hashing.countDown();
            return release.await(WAIT_SECONDS, TimeUnit.SECONDS);
        });
        SimpleMeterRegistry meters = new SimpleMeterRegistry();

        try (OffCarrierPasswordEncoder encoder = new OffCarrierPasswordEncoder(delegate, threads, queueCapacity);
             ExecutorService requests = Executors.newVirtualThreadPerTaskExecutor()) {
            encoder.registerMeters(meters);
            Gauge waiting = meters.get("onlineorder.password.hash.waiting").gauge();
            List<Future<Boolean>> taken = new ArrayList<>();
            for (int call = 0; call < threads; call++) {
                taken.add(requests.submit(() -> encoder.matches("secret", "hash")));
            }
            Assertions.assertTrue(hashing.await(WAIT_SECONDS, TimeUnit.SECONDS));
            for (int call = 0; call < queueCapacity; call++) {
                taken.add(requests.submit(() -> encoder.matches("secret", "hash")));
            }
            Awaitility.await().atMost(Duration.ofSeconds(WAIT_SECONDS)).until(() -> waiting.value() == queueCapacity);

            Assertions.assertThrows(PasswordHashingBusyException.class, () -> encoder.matches("one more", "hash"));

            Assertions.assertEquals(1, meters.get("onlineorder.password.hash.rejected").functionCounter().count());
            Assertions.assertEquals(queueCapacity, waiting.value());
            Assertions.assertEquals(threads, meters.get("onlineorder.password.hash.active").gauge().value());
            Assertions.assertEquals(threads, meters.get("onlineorder.password.hash.threads").gauge().value());
            release.countDown();
            for (Future<Boolean> check : taken) {
                Assertions.assertTrue(check.get(WAIT_SECONDS, TimeUnit.SECONDS));
            }
        }
    }


    /**
     * BCrypt refuses a password over 72 bytes with IllegalArgumentException: the caller gets the delegate's own
     * exception, not a wrapper around it.
     */
    @Test
    void theDelegatesOwnFailure_shouldReachTheCallerUnchanged() {
        IllegalArgumentException tooLong = new IllegalArgumentException("password cannot be more than 72 bytes");
        StackOverflowError error = new StackOverflowError("an Error, not an Exception");
        PasswordEncoder delegate = Mockito.mock(PasswordEncoder.class);
        Mockito.when(delegate.encode("too long")).thenThrow(tooLong);
        Mockito.when(delegate.matches("deep", "hash")).thenThrow(error);

        try (OffCarrierPasswordEncoder encoder = new OffCarrierPasswordEncoder(delegate, 1, 1)) {
            Assertions.assertSame(tooLong,
                    Assertions.assertThrows(IllegalArgumentException.class, () -> encoder.encode("too long")));
            Assertions.assertSame(error,
                    Assertions.assertThrows(StackOverflowError.class, () -> encoder.matches("deep", "hash")));
        }
    }


    @Test
    void anInterruptedWaiter_shouldGetBusyWithItsInterruptFlagSet_andItsHashShouldBeCancelled() throws Exception {
        CountDownLatch hashing = new CountDownLatch(1);
        CountDownLatch cancelled = new CountDownLatch(1);
        PasswordEncoder delegate = Mockito.mock(PasswordEncoder.class);
        Mockito.when(delegate.matches(Mockito.any(), Mockito.any())).thenAnswer(call -> {
            hashing.countDown();
            try {
                return new CountDownLatch(1).await(WAIT_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                cancelled.countDown();
                return false;
            }
        });
        AtomicReference<RuntimeException> thrown = new AtomicReference<>();
        AtomicBoolean interruptFlag = new AtomicBoolean();

        try (OffCarrierPasswordEncoder encoder = new OffCarrierPasswordEncoder(delegate, 1, 1)) {
            Thread waiter = Thread.ofVirtual().start(() -> {
                try {
                    encoder.matches("secret", "hash");
                } catch (RuntimeException ex) {
                    thrown.set(ex);
                }
                interruptFlag.set(Thread.currentThread().isInterrupted());
            });
            Assertions.assertTrue(hashing.await(WAIT_SECONDS, TimeUnit.SECONDS));

            waiter.interrupt();

            Assertions.assertTrue(waiter.join(Duration.ofSeconds(WAIT_SECONDS)), "the waiter did not return");
            Assertions.assertInstanceOf(PasswordHashingBusyException.class, thrown.get());
            Assertions.assertInstanceOf(InterruptedException.class, thrown.get().getCause());
            Assertions.assertTrue(interruptFlag.get(), "the waiter lost its interrupt flag");
            Assertions.assertTrue(cancelled.await(WAIT_SECONDS, TimeUnit.SECONDS),
                    "the hash nobody waits for was not cancelled");
        }
    }


    @Test
    void upgradeEncoding_shouldAskTheDelegateOnTheCallersThread() {
        AtomicReference<Thread> askedOn = new AtomicReference<>();
        PasswordEncoder delegate = Mockito.mock(PasswordEncoder.class);
        Mockito.when(delegate.upgradeEncoding("{noop}secret")).thenAnswer(call -> {
            askedOn.set(Thread.currentThread());
            return true;
        });

        try (OffCarrierPasswordEncoder encoder = new OffCarrierPasswordEncoder(delegate, 1, 1)) {
            Assertions.assertTrue(encoder.upgradeEncoding("{noop}secret"));
            Assertions.assertFalse(encoder.upgradeEncoding("{bcrypt}current"));
        }

        Assertions.assertSame(Thread.currentThread(), askedOn.get());
    }


    @Test
    void close_shouldLeaveNoPasswordHashThread_andRefuseLaterCalls() throws Exception {
        List<Thread> hashedOn = new CopyOnWriteArrayList<>();
        PasswordEncoder delegate = Mockito.mock(PasswordEncoder.class);
        Mockito.when(delegate.encode(Mockito.any())).thenAnswer(call -> {
            hashedOn.add(Thread.currentThread());
            return "hash";
        });
        OffCarrierPasswordEncoder encoder = new OffCarrierPasswordEncoder(delegate, 2, 2);
        // The pool starts a thread for each call until it has both.
        encoder.encode("first");
        encoder.encode("second");
        Assertions.assertEquals(2, hashedOn.stream().distinct().count());

        encoder.close();

        for (Thread thread : hashedOn) {
            Assertions.assertTrue(thread.join(Duration.ofSeconds(WAIT_SECONDS)), thread + " outlived close()");
        }
        Assertions.assertThrows(PasswordHashingBusyException.class, () -> encoder.encode("third"));
    }
}
