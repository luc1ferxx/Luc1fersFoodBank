package io.github.luc1ferxx.foodbank.observability;


import io.github.luc1ferxx.foodbank.repository.DeadLetterEventRepository;
import io.github.luc1ferxx.foodbank.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Measurement;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.CannotGetJdbcConnectionException;


import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;


@ExtendWith(OutputCaptureExtension.class)
class OperationalMetricsBinderTests {

    private final OutboxEventRepository outboxEventRepository = Mockito.mock(OutboxEventRepository.class);
    private final DeadLetterEventRepository deadLetterEventRepository = Mockito.mock(DeadLetterEventRepository.class);
    private final OperationalMetricsBinder binder =
            new OperationalMetricsBinder(outboxEventRepository, deadLetterEventRepository);
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();


    @BeforeEach
    void bind() {
        binder.bindTo(meterRegistry);
    }


    @Test
    void beforeTheFirstRefresh_everyGaugeReadsNaN() {
        assertEveryGaugeIsNaN();
        Mockito.verifyNoInteractions(outboxEventRepository, deadLetterEventRepository);
    }


    @Test
    void refresh_shouldReadElevenCountsThatTheGaugesServeWithoutTheDatabase() {
        stubCounts();

        binder.refresh();

        for (String status : List.of("PENDING", "PROCESSING", "FAILED", "ABANDONED")) {
            Mockito.verify(outboxEventRepository).countByStatus(status);
        }
        Mockito.verify(outboxEventRepository).countBlockedAggregates();
        Mockito.verify(outboxEventRepository).countBlockedEvents();
        Mockito.verify(outboxEventRepository).findOldestUnpublishedCreatedAt();
        for (String status : List.of("PENDING", "REPLAYING", "REPLAY_FAILED", "REPLAYED")) {
            Mockito.verify(deadLetterEventRepository).countByReplayStatus(status);
        }
        // Published rows are most of the table, and nothing reads their count.
        Mockito.verifyNoMoreInteractions(outboxEventRepository, deadLetterEventRepository);

        Assertions.assertEquals(4.0, gauge("onlineorder.outbox.events", "status", "pending"));
        Assertions.assertEquals(2.0, gauge("onlineorder.outbox.events", "status", "processing"));
        Assertions.assertEquals(3.0, gauge("onlineorder.outbox.events", "status", "failed"));
        Assertions.assertEquals(1.0, gauge("onlineorder.outbox.events", "status", "abandoned"));
        Assertions.assertEquals(6.0, gauge("onlineorder.outbox.backlog"));
        Assertions.assertEquals(3.0, gauge("onlineorder.outbox.failed"));
        Assertions.assertEquals(5.0, gauge("onlineorder.outbox.blocked_aggregates"));
        Assertions.assertEquals(7.0, gauge("onlineorder.outbox.blocked_events"));
        Assertions.assertEquals(0.0, oldestPendingAge().value(TimeUnit.SECONDS), "no unpublished events");
        Assertions.assertEquals(6.0, gauge("onlineorder.dead_letter.total"));
        Assertions.assertEquals(2.0, gauge("onlineorder.dead_letter.events", "replay_status", "pending"));
        Assertions.assertEquals(1.0, gauge("onlineorder.dead_letter.events", "replay_status", "replaying"));
        Assertions.assertEquals(1.0, gauge("onlineorder.dead_letter.events", "replay_status", "replay_failed"));
        Assertions.assertEquals(2.0, gauge("onlineorder.dead_letter.events", "replay_status", "replayed"));

        // A scrape measures every meter and runs no query.
        Assertions.assertEquals(14, meterRegistry.getMeters().size());
        meterRegistry.getMeters().forEach(meter -> {
            Assertions.assertNotEquals("published", meter.getId().getTag("status"), meter.getId()::toString);
            meter.measure().forEach(Measurement::getValue);
        });
        Mockito.verifyNoMoreInteractions(outboxEventRepository, deadLetterEventRepository);
    }


    @Test
    void aFailedRefresh_shouldStopAtTheFailureAndTurnEveryGaugeToNaNUntilARefreshSucceeds(CapturedOutput output) {
        stubCounts();
        binder.refresh();
        Mockito.when(outboxEventRepository.countBlockedEvents())
                .thenThrow(new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection"))
                .thenReturn(7L);
        Mockito.clearInvocations(outboxEventRepository, deadLetterEventRepository);

        binder.refresh();

        assertEveryGaugeIsNaN();
        Mockito.verify(outboxEventRepository, Mockito.never()).findOldestUnpublishedCreatedAt();
        Mockito.verifyNoInteractions(deadLetterEventRepository);
        Assertions.assertTrue(output.getOut().contains("Could not read the outbox and dead-letter counts, their gauges "
                + "read NaN until a refresh succeeds: org.springframework.jdbc.CannotGetJdbcConnectionException"),
                output::getOut);

        binder.refresh();

        Assertions.assertEquals(7.0, gauge("onlineorder.outbox.blocked_events"));
        Assertions.assertEquals(6.0, gauge("onlineorder.outbox.backlog"));
        Assertions.assertEquals(6.0, gauge("onlineorder.dead_letter.total"));
    }


    @Test
    void theOldestPendingAge_shouldBeTheAgeTheRefreshRead() throws InterruptedException {
        Mockito.when(outboxEventRepository.findOldestUnpublishedCreatedAt())
                .thenReturn(Optional.of(LocalDateTime.now().minusSeconds(120)))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(LocalDateTime.now().plusMinutes(5)));

        binder.refresh();
        double age = oldestPendingAge().value(TimeUnit.SECONDS);
        Assertions.assertTrue(age >= 120.0 && age < 150.0, () -> "Expected about 120s, got " + age);
        Thread.sleep(20);
        // The event may have been published since the read, so a later scrape must not add the time that passed.
        Assertions.assertEquals(age, oldestPendingAge().value(TimeUnit.SECONDS));

        binder.refresh();
        Assertions.assertEquals(0.0, oldestPendingAge().value(TimeUnit.SECONDS), "no unpublished events");

        binder.refresh();
        Assertions.assertEquals(0.0, oldestPendingAge().value(TimeUnit.SECONDS),
                "clock skew never reports a negative age");
    }


    private void stubCounts() {
        Mockito.when(outboxEventRepository.countByStatus("PENDING")).thenReturn(4L);
        Mockito.when(outboxEventRepository.countByStatus("PROCESSING")).thenReturn(2L);
        Mockito.when(outboxEventRepository.countByStatus("FAILED")).thenReturn(3L);
        Mockito.when(outboxEventRepository.countByStatus("ABANDONED")).thenReturn(1L);
        Mockito.when(outboxEventRepository.countBlockedAggregates()).thenReturn(5L);
        Mockito.when(outboxEventRepository.countBlockedEvents()).thenReturn(7L);
        Mockito.when(outboxEventRepository.findOldestUnpublishedCreatedAt()).thenReturn(Optional.empty());
        Mockito.when(deadLetterEventRepository.countByReplayStatus("PENDING")).thenReturn(2L);
        Mockito.when(deadLetterEventRepository.countByReplayStatus("REPLAYING")).thenReturn(1L);
        Mockito.when(deadLetterEventRepository.countByReplayStatus("REPLAY_FAILED")).thenReturn(1L);
        Mockito.when(deadLetterEventRepository.countByReplayStatus("REPLAYED")).thenReturn(2L);
    }


    private void assertEveryGaugeIsNaN() {
        Assertions.assertEquals(14, meterRegistry.getMeters().size());
        meterRegistry.getMeters().forEach(meter -> meter.measure().forEach(measurement ->
                Assertions.assertTrue(Double.isNaN(measurement.getValue()), meter.getId()::toString)));
    }


    private double gauge(String name, String... tags) {
        return meterRegistry.get(name).tags(tags).gauge().value();
    }


    private TimeGauge oldestPendingAge() {
        return meterRegistry.get("onlineorder.outbox.oldest_pending_age").timeGauge();
    }
}
