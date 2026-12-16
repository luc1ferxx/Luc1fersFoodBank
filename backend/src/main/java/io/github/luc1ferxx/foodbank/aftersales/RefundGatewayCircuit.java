package io.github.luc1ferxx.foodbank.aftersales;


import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;


import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;


/**
 * Per-process breaker for the provider, shared by submissions and lookups. Admission is before the
 * claim transaction, so opening it consumes neither a lease nor an attempt. No IO under this lock.
 */
final class RefundGatewayCircuit {
    private static final String PREFIX = "onlineorder.aftersales.refund_gateway.circuit.";
    private final Object lock = new Object();
    private final int threshold;
    private final long cooldown;
    private final LongSupplier nanos;
    private final AtomicLong blocked = new AtomicLong();
    private final AtomicLong openings = new AtomicLong();
    private int failures;
    private long generation;
    private long openedAt;
    private boolean open;
    private boolean probing;


    RefundGatewayCircuit(int threshold, Duration cooldown, LongSupplier nanos) {
        if (threshold < 0 || !cooldown.isPositive()) {
            throw new IllegalArgumentException("Refund circuit needs a nonnegative threshold and positive cooldown");
        }
        this.threshold = threshold;
        this.cooldown = cooldown.toNanos();
        this.nanos = nanos;
    }


    void bindTo(MeterRegistry registry) {
        registry.gauge(PREFIX + "open", this, c -> c.isOpen() ? 1 : 0);
        FunctionCounter.builder(PREFIX + "blocked", blocked, AtomicLong::get).register(registry);
        FunctionCounter.builder(PREFIX + "openings", openings, AtomicLong::get).register(registry);
    }


    boolean isOpen() {
        synchronized (lock) {
            return open;
        }
    }


    Permit acquire() {
        synchronized (lock) {
            if (open) {
                if (probing || nanos.getAsLong() - openedAt < cooldown) {
                    blocked.incrementAndGet();
                    return null;
                }
                probing = true;
            }
            return new Permit(generation);
        }
    }


    final class Permit implements AutoCloseable {
        private final long issued;
        private boolean done;

        private Permit(long issued) {
            this.issued = issued;
        }


        void record(RefundGatewayResult result) {
            synchronized (lock) {
                // A slow call from before the trip cannot close a newer circuit.
                if (done || generation != issued || threshold == 0) {
                    return;
                }
                done = true;
                probing = false;
                if (result instanceof RefundGatewayResult.Unknown
                        || result instanceof RefundGatewayResult.RetryableFailure) {
                    if (open || ++failures >= threshold) {
                        openings.incrementAndGet();
                        open = true;
                        openedAt = nanos.getAsLong();
                        generation++;
                    }
                } else {
                    // A definite provider answer, even a business rejection, means it responded.
                    failures = 0;
                    open = false;
                }
            }
        }


        @Override
        public void close() {
            synchronized (lock) {
                // No due work, interrupted wait or database failure. Let a later poll take the probe.
                if (!done && generation == issued) {
                    probing = false;
                    done = true;
                }
            }
        }
    }
}
