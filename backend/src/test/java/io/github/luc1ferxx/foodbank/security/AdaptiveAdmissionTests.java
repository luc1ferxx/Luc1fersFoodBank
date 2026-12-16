package io.github.luc1ferxx.foodbank.security;


import io.github.luc1ferxx.foodbank.error.ApiErrorResponseWriter;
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
            meters.gauge("process.cpu.usage", 0.4);
            meters.gauge("hikaricp.connections.pending", Tags.of("pool", "replica"), 12);
            meters.gauge("kafka.consumer.fetch.manager.records.lag.max", 200);
            for (int i = 0; i < 8; i++) {
                gate.sample();
            }
            Assertions.assertEquals(4, encoder.concurrency());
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
