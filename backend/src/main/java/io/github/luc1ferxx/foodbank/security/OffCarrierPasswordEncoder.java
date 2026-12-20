package io.github.luc1ferxx.foodbank.security;


import io.github.luc1ferxx.foodbank.exception.PasswordHashingBusyException;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.security.crypto.password.PasswordEncoder;


import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;


/**
 * Hashes and checks passwords with another encoder on platform threads of its own, password-hash-N, while the caller
 * waits for the result. A BCrypt hash or check is about 60 ms of CPU, and JDK 21 does not time-slice virtual threads:
 * run on a request's virtual thread it kept its carrier until it ended, and a pod has as many carriers as CPUs (2 in
 * the Kubernetes pods), so two logins at once held up every other request. On threads of their own the hashes share
 * the CPUs with the carriers under the operating system's scheduler, and the request parks while it waits, which
 * frees its carrier.
 *
 * <p>One thread per CPU unless a smaller limit is configured to leave CPU for the publisher and listeners.
 * The queue stays at 32 places per CPU even with a lower limit, so a smaller pool can increase login wait time.
 * One more is
 * refused with {@link PasswordHashingBusyException}, which the login (AppConfig) and the API (ApiExceptionHandler)
 * answer 503 with Retry-After. A caller should hold no pooled database connection while it waits here: the signup
 * hashes before its transaction begins, and a login's check runs in none. Only an admin's new staff login
 * (CustomerService.createStaffLogin) hashes inside its caller's transaction, which is rare.
 *
 * <p>The pool stays a private field: an Executor, TaskExecutor or TaskScheduler bean would make Spring Boot back off
 * its own executors and scheduler.
 */
public final class OffCarrierPasswordEncoder implements PasswordEncoder, AutoCloseable {

    private static final int QUEUED_PER_CPU = 32;

    private final PasswordEncoder delegate;
    private final ThreadPoolExecutor pool;
    private final LongAdder rejected = new LongAdder();


    public OffCarrierPasswordEncoder(PasswordEncoder delegate, int threadLimit) {
        this(delegate, workers(threadLimit, Runtime.getRuntime().availableProcessors()),
                QUEUED_PER_CPU * Runtime.getRuntime().availableProcessors());
    }


    static int workers(int limit, int processors) {
        if (limit < 0) {
            throw new IllegalArgumentException("app.security.password-hash-threads must be zero (auto) or positive");
        }
        return limit == 0 ? processors : Math.min(limit, processors);
    }


    /**
     * @param threads       the most hashes running at once; at least 1
     * @param queueCapacity the most hashes waiting for a thread; at least 1
     */
    OffCarrierPasswordEncoder(PasswordEncoder delegate, int threads, int queueCapacity) {
        this.delegate = delegate;
        AtomicInteger created = new AtomicInteger();
        this.pool = new ThreadPoolExecutor(threads, threads, 60, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity), runnable -> {
                    Thread thread = new Thread(runnable, "password-hash-" + created.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
        // Idle threads end after a minute; an application that hashes nothing (most test contexts) holds none.
        this.pool.allowCoreThreadTimeOut(true);
    }


    /**
     * The pool's meters, with admission on or off. AppConfig registers them on the encoder it builds, not through a
     * MeterBinder bean, so they read this pool whatever type the bean is declared or wrapped as.
     */
    public void registerMeters(MeterRegistry meters) {
        Gauge.builder("onlineorder.password.hash.threads", pool, ThreadPoolExecutor::getMaximumPoolSize)
                .description("Most password hashes and checks that run at once (AdaptiveAdmission may lower it)")
                .register(meters);
        Gauge.builder("onlineorder.password.hash.active", pool, ThreadPoolExecutor::getActiveCount)
                .description("Password hashes and checks running")
                .register(meters);
        Gauge.builder("onlineorder.password.hash.waiting", pool, executor -> executor.getQueue().size())
                .description("Password hashes and checks waiting for a thread")
                .register(meters);
        FunctionCounter.builder("onlineorder.password.hash.rejected", rejected, LongAdder::doubleValue)
                .description("Password hashes and checks refused (503): every thread busy and the queue full")
                .register(meters);
    }


    int concurrency() {
        return pool.getMaximumPoolSize();
    }


    int waiting() {
        return pool.getQueue().size();
    }


    // Only the admission controller resizes the pool. Busy workers finish before excess threads retire.
    void resize(int workers) {
        if (workers > pool.getMaximumPoolSize()) {
            pool.setMaximumPoolSize(workers);
            pool.setCorePoolSize(workers);
        } else {
            pool.setCorePoolSize(workers);
            pool.setMaximumPoolSize(workers);
        }
    }


    @Override
    public String encode(CharSequence rawPassword) {
        return onPool(() -> delegate.encode(rawPassword));
    }


    @Override
    public boolean matches(CharSequence rawPassword, String encodedPassword) {
        return onPool(() -> delegate.matches(rawPassword, encodedPassword));
    }


    /**
     * On the caller's thread: it reads the stored hash's prefix and cost, and hashes nothing.
     */
    @Override
    public boolean upgradeEncoding(String encodedPassword) {
        return delegate.upgradeEncoding(encodedPassword);
    }


    /**
     * Lets the hashes already taken finish, so their callers get an answer, and refuses any later one.
     */
    @Override
    public void close() {
        pool.shutdown();
    }


    /**
     * Waits with Future.get, which parks a virtual thread without pinning it to its carrier.
     *
     * @throws PasswordHashingBusyException when the queue is full or the pool closed, or when the caller is
     *                                      interrupted while it waits (its interrupt flag stays set)
     */
    private <T> T onPool(Supplier<T> hash) {
        Future<T> result;
        try {
            result = pool.submit(hash::get);
        } catch (RejectedExecutionException ex) {
            rejected.increment();
            throw new PasswordHashingBusyException(
                    "No password-hash thread took the hash: their queue is full, or the encoder is closed", ex);
        }
        try {
            return result.get();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            result.cancel(true);
            throw new PasswordHashingBusyException("Interrupted while waiting for a password hash", ex);
        } catch (ExecutionException ex) {
            // The delegate's own failure, unchanged: BCrypt's IllegalArgumentException for a password over 72 bytes.
            // A Supplier throws nothing checked, so the cause is an Error or a RuntimeException.
            if (ex.getCause() instanceof Error error) {
                throw error;
            }
            throw (RuntimeException) ex.getCause();
        }
    }
}
