package io.github.luc1ferxx.foodbank.observability;


import io.github.luc1ferxx.foodbank.repository.DeadLetterEventRepository;
import io.github.luc1ferxx.foodbank.repository.OutboxEventRepository;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;


import java.time.LocalDateTime;
import java.util.Optional;
import java.util.concurrent.TimeUnit;


class OperationalMetricsBinderTests {

    @Test
    void bindTo_shouldExposeOutboxBacklogFailedAndStatusGauges() {
        OutboxEventRepository outboxEventRepository = Mockito.mock(OutboxEventRepository.class);
        DeadLetterEventRepository deadLetterEventRepository = Mockito.mock(DeadLetterEventRepository.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        Mockito.when(outboxEventRepository.countByStatus("PENDING")).thenReturn(4L);
        Mockito.when(outboxEventRepository.countByStatus("PROCESSING")).thenReturn(2L);
        Mockito.when(outboxEventRepository.countByStatus("FAILED")).thenReturn(3L);
        Mockito.when(outboxEventRepository.countByStatuses("PENDING", "PROCESSING")).thenReturn(6L);
        Mockito.when(deadLetterEventRepository.countByReplayStatuses("PENDING", "REPLAYING", "REPLAY_FAILED", "REPLAYED")).thenReturn(6L);
        Mockito.when(deadLetterEventRepository.countByReplayStatus("PENDING")).thenReturn(2L);
        Mockito.when(deadLetterEventRepository.countByReplayStatus("REPLAYING")).thenReturn(1L);
        Mockito.when(deadLetterEventRepository.countByReplayStatus("REPLAY_FAILED")).thenReturn(1L);
        Mockito.when(deadLetterEventRepository.countByReplayStatus("REPLAYED")).thenReturn(2L);

        new OperationalMetricsBinder(outboxEventRepository, deadLetterEventRepository).bindTo(meterRegistry);

        Assertions.assertEquals(4.0, meterRegistry.get("onlineorder.outbox.events").tag("status", "pending").gauge().value());
        Assertions.assertEquals(2.0, meterRegistry.get("onlineorder.outbox.events").tag("status", "processing").gauge().value());
        Assertions.assertEquals(3.0, meterRegistry.get("onlineorder.outbox.events").tag("status", "failed").gauge().value());
        Assertions.assertEquals(6.0, meterRegistry.get("onlineorder.outbox.backlog").gauge().value());
        Assertions.assertEquals(3.0, meterRegistry.get("onlineorder.outbox.failed").gauge().value());
        Assertions.assertEquals(6.0, meterRegistry.get("onlineorder.dead_letter.total").gauge().value());
        Assertions.assertEquals(2.0, meterRegistry.get("onlineorder.dead_letter.events").tag("replay_status", "pending").gauge().value());
        Assertions.assertEquals(1.0, meterRegistry.get("onlineorder.dead_letter.events").tag("replay_status", "replaying").gauge().value());
        Assertions.assertEquals(1.0, meterRegistry.get("onlineorder.dead_letter.events").tag("replay_status", "replay_failed").gauge().value());
        Assertions.assertEquals(2.0, meterRegistry.get("onlineorder.dead_letter.events").tag("replay_status", "replayed").gauge().value());

        // Published rows are most of the table, and nothing reads their count: no series, and measuring every meter
        // never asks the repository for it.
        meterRegistry.getMeters().forEach(meter -> {
            Assertions.assertNotEquals("published", meter.getId().getTag("status"), meter.getId()::toString);
            meter.measure().forEach(measurement -> measurement.getValue());
        });
        Mockito.verify(outboxEventRepository, Mockito.never()).countByStatus("PUBLISHED");
    }


    @Test
    void bindTo_shouldExposeAgeOfOldestUnpublishedOutboxEventInSeconds() {
        OutboxEventRepository outboxEventRepository = Mockito.mock(OutboxEventRepository.class);
        DeadLetterEventRepository deadLetterEventRepository = Mockito.mock(DeadLetterEventRepository.class);
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        Mockito.when(outboxEventRepository.findOldestUnpublishedCreatedAt())
                .thenReturn(Optional.of(LocalDateTime.now().minusSeconds(90)))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(LocalDateTime.now().plusMinutes(5)));

        new OperationalMetricsBinder(outboxEventRepository, deadLetterEventRepository).bindTo(meterRegistry);
        TimeGauge age = meterRegistry.get("onlineorder.outbox.oldest_pending_age").timeGauge();

        double oldestAgeSeconds = age.value(TimeUnit.SECONDS);
        Assertions.assertTrue(
                oldestAgeSeconds >= 90.0 && oldestAgeSeconds < 120.0,
                () -> "Expected about 90s, got " + oldestAgeSeconds
        );
        Assertions.assertEquals(0.0, age.value(TimeUnit.SECONDS), "no unpublished events");
        Assertions.assertEquals(0.0, age.value(TimeUnit.SECONDS), "clock skew never reports a negative age");
    }
}
