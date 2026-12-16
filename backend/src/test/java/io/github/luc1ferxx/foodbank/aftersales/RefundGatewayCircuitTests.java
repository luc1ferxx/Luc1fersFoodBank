package io.github.luc1ferxx.foodbank.aftersales;


import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;


import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;


class RefundGatewayCircuitTests {
    private static final Duration WAIT = Duration.ofSeconds(1);


    @Test
    void allowsOnlyOneProbeAndIgnoresCompletionsFromBeforeTheTrip() {
        var now = new AtomicLong();
        var circuit = new RefundGatewayCircuit(2, WAIT, now::get);
        var metrics = new SimpleMeterRegistry();
        circuit.bindTo(metrics);
        var unknown = new RefundGatewayResult.Unknown("timeout");
        var answered = new RefundGatewayResult.NotFound();
        var first = circuit.acquire();
        circuit.acquire().record(unknown);
        circuit.acquire().record(new RefundGatewayResult.PermanentFailure("declined"));
        circuit.acquire().record(unknown);
        Assertions.assertFalse(circuit.isOpen());
        circuit.acquire().record(new RefundGatewayResult.RetryableFailure("unavailable"));
        Assertions.assertTrue(circuit.isOpen());
        now.set(WAIT.toNanos() - 1);
        Assertions.assertNull(circuit.acquire());
        now.incrementAndGet();
        circuit.acquire().close(); // No eligible row during the first poll.
        try (var probe = circuit.acquire()) {
            first.record(answered);
            first.close();
            Assertions.assertNull(circuit.acquire());
            probe.record(unknown);
        }
        Assertions.assertNull(circuit.acquire());
        String prefix = "onlineorder.aftersales.refund_gateway.circuit.";
        Assertions.assertEquals(1, metrics.get(prefix + "open").gauge().value());
        Assertions.assertEquals(2, metrics.get(prefix + "openings").functionCounter().count());
        Assertions.assertEquals(3, metrics.get(prefix + "blocked").functionCounter().count());
        now.addAndGet(WAIT.toNanos());
        circuit.acquire().record(answered);
        Assertions.assertFalse(circuit.isOpen());
        Assertions.assertEquals(0, metrics.get(prefix + "open").gauge().value());
        metrics.close();
    }


    @Test
    void validatesOptionsAndStaysDisabledAtZero() {
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> new RefundGatewayCircuit(-1, WAIT, System::nanoTime));
        Assertions.assertThrows(IllegalArgumentException.class,
                () -> new RefundGatewayCircuit(1, Duration.ZERO, System::nanoTime));
        var disabled = new RefundGatewayCircuit(0, WAIT, System::nanoTime);
        disabled.acquire().record(new RefundGatewayResult.Unknown("timeout"));
        Assertions.assertFalse(disabled.isOpen());
    }
}
