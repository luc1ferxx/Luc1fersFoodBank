package io.github.luc1ferxx.foodbank.security;


import io.github.luc1ferxx.foodbank.error.ApiErrorResponseWriter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;


import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;


class AdaptiveAdmissionTests {

    @Test
    void admissionWaitIsBoundedAndAnAvailableSlotWakesTheQueuedRequest() throws Exception {
        var meters = new SimpleMeterRegistry();
        var errors = Mockito.mock(ApiErrorResponseWriter.class);
        try (var encoder = new OffCarrierPasswordEncoder(Mockito.mock(PasswordEncoder.class), 1, 32);
             var worker = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int invalid : new int[]{-1, 2001}) {
                Assertions.assertThrows(IllegalArgumentException.class,
                        () -> new AdaptiveAdmission(encoder, errors, meters, 2, invalid));
            }
            var gate = new AdaptiveAdmission(encoder, errors, meters, 2, 2000);
            var waiting = meters.get("onlineorder.admission.checkout.waiting").gauge();
            var first = new MockHttpServletRequest("POST", "/payments/checkout");
            var second = new MockHttpServletRequest("POST", "/cart/checkout");
            var response = new MockHttpServletResponse();
            Assertions.assertTrue(gate.preHandle(first, response, this));
            var admitted = worker.submit(() -> gate.preHandle(second, new MockHttpServletResponse(), this));
            try {
                Awaitility.await().atMost(Duration.ofSeconds(1)).until(() -> waiting.value() == 1);
            } finally {
                gate.afterCompletion(first, response, this, null);
            }
            Assertions.assertTrue(admitted.get(2, TimeUnit.SECONDS));
            gate.afterCompletion(second, new MockHttpServletResponse(), this, null);
            Assertions.assertEquals(0, waiting.value());
            Mockito.verifyNoInteractions(errors);
        }
    }


    @Test
    void theFeedbackLoopRequiresSustainedPressureAndGraduallyRecoversWithoutExceedingTheCap() {
        var meters = new SimpleMeterRegistry();
        try (var encoder = new OffCarrierPasswordEncoder(Mockito.mock(PasswordEncoder.class), 8, 128)) {
            var gate = new AdaptiveAdmission(encoder, Mockito.mock(ApiErrorResponseWriter.class), meters, 24, 250);
            var limit = meters.get("onlineorder.admission.checkout.limit").gauge();
            gate.addInterceptors(new InterceptorRegistry());
            gate.sample();
            gate.adjust(0.9, 0, 0);
            gate.adjust(0.6, 0, 0);
            gate.adjust(0.9, 0, 0);
            Assertions.assertEquals(8, encoder.concurrency());
            Assertions.assertEquals(18, limit.value());
            gate.adjust(0.9, 0, 0);
            Assertions.assertEquals(6, encoder.concurrency());
            Assertions.assertEquals(12, limit.value());
            gate.adjust(0.2, 2, 0);
            gate.adjust(0.2, 2, 0);
            Assertions.assertEquals(4, encoder.concurrency());
            for (int i = 0; i < 4; i++) {
                gate.adjust(0.25, 0, 0);
            }
            Assertions.assertEquals(4, encoder.concurrency());
            gate.adjust(0.25, 0, 0);
            Assertions.assertEquals(5, encoder.concurrency());
            for (int i = 0; i < 30; i++) {
                gate.adjust(0.25, 0, 0);
            }
            Assertions.assertEquals(8, encoder.concurrency());
            Assertions.assertEquals(18, limit.value());
            // Supplier gauges keep a strong reference; a boxed number registered directly is held weakly.
            Gauge.builder("process.cpu.usage", () -> 0.4).register(meters);
            Gauge.builder("hikaricp.connections.pending", () -> 12)
                    .tags(Tags.of("pool", "onlineorder-db-replica-1")).register(meters);
            for (int i = 0; i < 8; i++) {
                gate.sample();
            }
            // Only the primary pool's waiters count: twelve on a replica pool cut nothing, two on the primary do.
            Assertions.assertEquals(8, encoder.concurrency());
            var primary = Gauge.builder("hikaricp.connections.pending", () -> 2)
                    .tags(Tags.of("pool", "onlineorder-db")).register(meters);
            gate.sample();
            gate.sample();
            Assertions.assertEquals(6, encoder.concurrency());
            meters.remove(primary);
            Gauge.builder("kafka.consumer.fetch.manager.records.lag.max", () -> 200).register(meters);
            gate.sample();
            gate.sample();
            Assertions.assertEquals(4, encoder.concurrency());
        }
    }


    @Test
    void aLoginBacklogHoldsTheHashWorkersButNotTheCheckoutLimit() throws Exception {
        var meters = new SimpleMeterRegistry();
        var release = new CountDownLatch(1);
        var delegate = Mockito.mock(PasswordEncoder.class);
        Mockito.when(delegate.matches(Mockito.any(), Mockito.any()))
                .thenAnswer(call -> release.await(5, TimeUnit.SECONDS));
        try (var encoder = new OffCarrierPasswordEncoder(delegate, 8, 32);
             var logins = Executors.newVirtualThreadPerTaskExecutor()) {
            // A cut takes a quarter of the 8 workers. 32 connections give a ceiling of 24 slots (3/4): a cut leaves
            // 16 (2/3) and a restore adds 3 (1/8). Eight checks hold the workers, the ninth waits in the queue.
            var gate = new AdaptiveAdmission(encoder, Mockito.mock(ApiErrorResponseWriter.class), meters, 32, 250);
            var limit = meters.get("onlineorder.admission.checkout.limit").gauge();
            try {
                for (int i = 0; i < 9; i++) {
                    logins.submit(() -> encoder.matches("raw", "hash"));
                }
                Awaitility.await().atMost(Duration.ofSeconds(2)).until(() -> encoder.waiting() == 1);
                gate.adjust(0.9, 0, 0);
                gate.adjust(0.9, 0, 0);
                Assertions.assertEquals(6, encoder.concurrency());
                Assertions.assertEquals(16, limit.value());
                // The dead band (one pool waiter, or lag 20-99) neither cuts nor restores.
                for (int i = 0; i < 5; i++) {
                    gate.adjust(0.3, 1, 0);
                }
                Assertions.assertEquals(16, limit.value());
                for (int i = 0; i < 5; i++) {
                    gate.adjust(0.3, 0, 20);
                }
                Assertions.assertEquals(16, limit.value());
                for (int i = 0; i < 5; i++) {
                    gate.adjust(0.6, 0, 0);
                }
                Assertions.assertEquals(19, limit.value());
                Assertions.assertEquals(6, encoder.concurrency());
                for (int i = 0; i < 10; i++) {
                    gate.adjust(0.3, 0, 0);
                }
                Assertions.assertEquals(24, limit.value());
                Assertions.assertEquals(6, encoder.concurrency());
                Assertions.assertEquals(1, encoder.waiting());
                release.countDown();
                Awaitility.await().atMost(Duration.ofSeconds(2)).until(() -> encoder.waiting() == 0);
                for (int i = 0; i < 4; i++) {
                    gate.adjust(0.3, 0, 0);
                }
                Assertions.assertEquals(6, encoder.concurrency());
                gate.adjust(0.3, 0, 0);
                Assertions.assertEquals(7, encoder.concurrency());
            } finally {
                release.countDown();
            }
        }
    }


    @Test
    void refusesExcessCheckoutBeforeAnyTransactionAndReleasesOnControllerFailure() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var encoder = new OffCarrierPasswordEncoder(Mockito.mock(PasswordEncoder.class), 1, 32)) {
            var errors = Mockito.mock(ApiErrorResponseWriter.class);
            var gate = new AdaptiveAdmission(encoder, errors, meters, 2, 0);
            var request = new MockHttpServletRequest("POST", "/payments/checkout");
            var response = new MockHttpServletResponse();
            Assertions.assertTrue(gate.preHandle(request, response, this));
            Assertions.assertFalse(gate.preHandle(request, response, this));
            Assertions.assertEquals("1", response.getHeader("Retry-After"));
            Mockito.verify(errors).write(Mockito.eq(request), Mockito.eq(response),
                    Mockito.eq(HttpStatus.SERVICE_UNAVAILABLE), Mockito.eq("SERVICE_UNAVAILABLE"), Mockito.anyString());
            gate.afterCompletion(request, response, this, new IllegalStateException());
            Assertions.assertTrue(gate.preHandle(request, response, this));
            gate.afterCompletion(request, response, this, null);
            request.setMethod("OPTIONS");
            Assertions.assertTrue(gate.preHandle(request, response, this));
            gate.afterCompletion(request, response, this, null);
            Assertions.assertEquals(1, meters.get("onlineorder.admission.checkout.rejected").counter().count());
        }
    }
}
