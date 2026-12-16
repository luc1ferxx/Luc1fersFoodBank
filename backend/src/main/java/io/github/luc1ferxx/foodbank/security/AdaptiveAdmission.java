package io.github.luc1ferxx.foodbank.security;


import io.github.luc1ferxx.foodbank.error.ApiErrorResponseWriter;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;


import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;


/**
 * Per-instance admission for the expensive parts of sign-in and payment. Independent of Redis request quotas.
 * Waiting for a checkout slot happens before the controller borrows a connection. No consumer holds a slot.
 * Narrowing a limit never interrupts a request that has already entered.
 */
@Component
@ConditionalOnProperty(name = "app.admission.enabled", havingValue = "true")
public final class AdaptiveAdmission implements WebMvcConfigurer, HandlerInterceptor {

    private final OffCarrierPasswordEncoder encoder;
    private final ApiErrorResponseWriter errors;
    private final MeterRegistry meters;
    private final Counter refusals;
    private final int hashCeiling;
    private final int checkoutCeiling;
    private final CheckoutSlots slots;
    private final int checkoutWaitMs;
    private int hot;
    private int calmStreak;
    private int quietStreak;


    public AdaptiveAdmission(OffCarrierPasswordEncoder encoder, ApiErrorResponseWriter errors, MeterRegistry meters,
                             @Value("${spring.datasource.hikari.maximum-pool-size:30}") int connections,
                             @Value("${app.admission.checkout-wait-ms:250}") int checkoutWaitMs) {
        if (checkoutWaitMs < 0 || checkoutWaitMs > 2000) {
            throw new IllegalArgumentException("Checkout admission wait must be between 0 and 2000 ms");
        }
        this.checkoutWaitMs = checkoutWaitMs;
        this.encoder = encoder;
        this.errors = errors;
        this.meters = meters;
        hashCeiling = encoder.concurrency();
        checkoutCeiling = Math.max(1, connections * 3 / 4);
        slots = new CheckoutSlots(checkoutCeiling);
        meters.gauge("onlineorder.admission.checkout.waiting", slots, CheckoutSlots::getQueueLength);
        meters.gauge("onlineorder.admission.hash.workers", encoder, OffCarrierPasswordEncoder::concurrency);
        meters.gauge("onlineorder.admission.hash.waiting", encoder, OffCarrierPasswordEncoder::waiting);
        meters.gauge("onlineorder.admission.checkout.limit", slots, s -> s.limit);
        refusals = meters.counter("onlineorder.admission.checkout.rejected");
    }


    @Scheduled(fixedDelay = 1000)
    void sample() {
        Gauge process = meters.find("process.cpu.usage").gauge();
        double cpu = process == null ? Double.NaN : process.value();
        double pending = meters.find("hikaricp.connections.pending").tag("pool", "onlineorder-db").gauges()
                .stream().mapToDouble(Gauge::value).filter(Double::isFinite).max().orElse(0);
        double lag = meters.find("kafka.consumer.fetch.manager.records.lag.max").gauges()
                .stream().mapToDouble(Gauge::value).filter(Double::isFinite).max().orElse(0);
        adjust(cpu, pending, lag);
    }


    // A dead band and consecutive samples avoid changing the limits for every scrape. Restore gradually.
    void adjust(double cpu, double pending, double lag) {
        boolean pressure = cpu >= 0.70 || pending >= 2 || lag >= 100;
        // The slots ignore the hash queue: a queued login holds no pooled connection.
        boolean calm = !pressure && pending == 0 && lag < 20;
        boolean quiet = calm && (Double.isNaN(cpu) || cpu < 0.55) && encoder.waiting() == 0;
        hot = pressure ? hot + 1 : 0;
        calmStreak = calm ? calmStreak + 1 : 0;
        quietStreak = quiet ? quietStreak + 1 : 0;
        if (hot >= 2) {
            hot = 0;
            int floor = (hashCeiling + 1) / 2;
            int reduced = Math.max(floor, encoder.concurrency() - Math.max(1, hashCeiling / 4));
            if (reduced < encoder.concurrency()) {
                encoder.resize(reduced);
            }
            slots.resize(Math.max(1, checkoutCeiling * 2 / 3));
        } else {
            if (calmStreak >= 5) {
                calmStreak = 0;
                slots.resize(Math.min(checkoutCeiling, slots.limit + Math.max(1, checkoutCeiling / 8)));
            }
            if (quietStreak >= 5) {
                quietStreak = 0;
                if (encoder.concurrency() < hashCeiling) {
                    encoder.resize(encoder.concurrency() + 1);
                }
            }
        }
    }


    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/payments/checkout", "/cart/checkout");
    }


    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        if (!"POST".equals(request.getMethod())) {
            return true;
        }
        try {
            if (slots.tryAcquire(checkoutWaitMs, TimeUnit.MILLISECONDS)) {
                return true;
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        refusals.increment();
        response.setHeader(HttpHeaders.RETRY_AFTER, "1");
        errors.write(request, response, HttpStatus.SERVICE_UNAVAILABLE, "SERVICE_UNAVAILABLE",
                "Checkout is busy. Retry with the same idempotency key.");
        return false;
    }


    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        // MVC calls afterCompletion only if this interceptor's preHandle succeeded.
        if ("POST".equals(request.getMethod())) {
            slots.release();
        }
    }


    private static final class CheckoutSlots extends Semaphore {
        private static final long serialVersionUID = 1L;
        private volatile int limit;

        CheckoutSlots(int permits) {
            super(permits, true);
            limit = permits;
        }

        void resize(int next) {
            int change = next - limit;
            if (change < 0) {
                reducePermits(-change);
            } else if (change > 0) {
                release(change);
            }
            limit = next;
        }
    }
}
