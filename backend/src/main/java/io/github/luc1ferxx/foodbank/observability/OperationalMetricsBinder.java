package io.github.luc1ferxx.foodbank.observability;


import io.github.luc1ferxx.foodbank.messaging.OutboxStatus;
import io.github.luc1ferxx.foodbank.repository.DeadLetterEventRepository;
import io.github.luc1ferxx.foodbank.repository.OutboxEventRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;


import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.ToDoubleFunction;
import java.util.stream.Collectors;


/**
 * Outbox and dead-letter gauges, read from the database every 15 seconds by a scheduled job, never on a scrape: a
 * scrape that waited on a database that is down or a pool that is exhausted would time out, and take every other series
 * of the instance with it. Every gauge reads NaN before the first read and after a failed one.
 */
@Component
public class OperationalMetricsBinder implements MeterBinder {

    private static final Logger LOGGER = LoggerFactory.getLogger(OperationalMetricsBinder.class);

    private static final String OUTBOX_STATUS_PENDING = OutboxStatus.PENDING.name();
    private static final String OUTBOX_STATUS_PROCESSING = OutboxStatus.PROCESSING.name();
    private static final String OUTBOX_STATUS_FAILED = OutboxStatus.FAILED.name();
    private static final String OUTBOX_STATUS_ABANDONED = OutboxStatus.ABANDONED.name();
    private static final List<String> OUTBOX_STATUSES = List.of(
            OUTBOX_STATUS_PENDING, OUTBOX_STATUS_PROCESSING, OUTBOX_STATUS_FAILED, OUTBOX_STATUS_ABANDONED);

    private static final String REPLAY_STATUS_PENDING = "PENDING";
    private static final String REPLAY_STATUS_REPLAYING = "REPLAYING";
    private static final String REPLAY_STATUS_FAILED = "REPLAY_FAILED";
    private static final String REPLAY_STATUS_REPLAYED = "REPLAYED";
    private static final List<String> REPLAY_STATUSES = List.of(
            REPLAY_STATUS_PENDING, REPLAY_STATUS_REPLAYING, REPLAY_STATUS_FAILED, REPLAY_STATUS_REPLAYED);

    private final OutboxEventRepository outboxEventRepository;
    private final DeadLetterEventRepository deadLetterEventRepository;
    /** The last successful read; null before the first one and after a failed one. */
    private volatile Snapshot snapshot;


    public OperationalMetricsBinder(
            OutboxEventRepository outboxEventRepository,
            DeadLetterEventRepository deadLetterEventRepository
    ) {
        this.outboxEventRepository = outboxEventRepository;
        this.deadLetterEventRepository = deadLetterEventRepository;
    }


    @Override
    public void bindTo(MeterRegistry registry) {
        bindOutboxStatus(registry, OUTBOX_STATUS_PENDING, "pending");
        bindOutboxStatus(registry, OUTBOX_STATUS_PROCESSING, "processing");
        bindOutboxStatus(registry, OUTBOX_STATUS_FAILED, "failed");
        // No "published" series: it counted most of the table on every scrape (11-30 ms per 500,000 rows) for a
        // number no dashboard or alert reads.
        bindOutboxStatus(registry, OUTBOX_STATUS_ABANDONED, "abandoned");

        Gauge.builder("onlineorder.outbox.backlog", () -> read(
                        s -> s.outbox().get(OUTBOX_STATUS_PENDING) + s.outbox().get(OUTBOX_STATUS_PROCESSING)))
                .description("Outbox events waiting for publish or currently claimed by the publisher")
                .register(registry);
        Gauge.builder("onlineorder.outbox.failed", () -> read(s -> s.outbox().get(OUTBOX_STATUS_FAILED)))
                .description("Outbox events that reached FAILED and require operator action")
                .register(registry);
        TimeGauge.builder("onlineorder.outbox.oldest_pending_age", () -> read(Snapshot::oldestPendingAgeSeconds),
                        TimeUnit.SECONDS)
                .description("Age of the oldest outbox event not yet published (PENDING or PROCESSING), 0 when none")
                .register(registry);
        Gauge.builder("onlineorder.outbox.blocked_aggregates", () -> read(Snapshot::blockedAggregates))
                .description("Aggregates whose later outbox events wait behind a FAILED event of the same aggregate "
                        + "(the publisher keeps each aggregate's events in order)")
                .register(registry);
        Gauge.builder("onlineorder.outbox.blocked_events", () -> read(Snapshot::blockedEvents))
                .description("Unpublished outbox events held back behind a FAILED event of their aggregate")
                .register(registry);

        Gauge.builder("onlineorder.dead_letter.total",
                        () -> read(s -> s.deadLetters().values().stream().mapToLong(Long::longValue).sum()))
                .description("Total persisted Kafka dead-letter events")
                .register(registry);
        bindDeadLetterStatus(registry, REPLAY_STATUS_PENDING, "pending");
        bindDeadLetterStatus(registry, REPLAY_STATUS_REPLAYING, "replaying");
        bindDeadLetterStatus(registry, REPLAY_STATUS_FAILED, "replay_failed");
        bindDeadLetterStatus(registry, REPLAY_STATUS_REPLAYED, "replayed");
    }


    /**
     * Each count is a statement of its own, not one transaction, so a refresh never holds one table's lock while it
     * waits for another's. The first failure ends the refresh.
     */
    @Scheduled(fixedDelay = 15000)
    public void refresh() {
        try {
            Map<String, Long> outbox = OUTBOX_STATUSES.stream()
                    .collect(Collectors.toUnmodifiableMap(Function.identity(), outboxEventRepository::countByStatus));
            long blockedAggregates = outboxEventRepository.countBlockedAggregates();
            long blockedEvents = outboxEventRepository.countBlockedEvents();
            // Stored as an age: one derived at scrape time would keep growing for an event published since this read.
            double oldestPendingAgeSeconds = outboxEventRepository.findOldestUnpublishedCreatedAt()
                    .map(OperationalMetricsBinder::ageSeconds)
                    .orElse(0.0);
            Map<String, Long> deadLetters = REPLAY_STATUSES.stream().collect(
                    Collectors.toUnmodifiableMap(Function.identity(), deadLetterEventRepository::countByReplayStatus));
            snapshot = new Snapshot(outbox, blockedAggregates, blockedEvents, oldestPendingAgeSeconds, deadLetters);
        } catch (RuntimeException ex) {
            snapshot = null;
            LOGGER.warn("Could not read the outbox and dead-letter counts, their gauges read NaN until a refresh "
                    + "succeeds: {}", ex.toString());
        }
    }


    private void bindOutboxStatus(MeterRegistry registry, String status, String tagValue) {
        Gauge.builder("onlineorder.outbox.events", () -> read(s -> s.outbox().get(status)))
                .description("Outbox events grouped by publisher status")
                .tag("status", tagValue)
                .register(registry);
    }


    private void bindDeadLetterStatus(MeterRegistry registry, String replayStatus, String tagValue) {
        Gauge.builder("onlineorder.dead_letter.events", () -> read(s -> s.deadLetters().get(replayStatus)))
                .description("Persisted Kafka dead-letter events grouped by replay status")
                .tag("replay_status", tagValue)
                .register(registry);
    }


    private double read(ToDoubleFunction<Snapshot> value) {
        Snapshot current = snapshot;
        return current == null ? Double.NaN : value.applyAsDouble(current);
    }


    private static double ageSeconds(LocalDateTime createdAt) {
        // created_at is written with LocalDateTime.now() in this JVM's time zone.
        long ageMillis = Duration.between(createdAt, LocalDateTime.now()).toMillis();
        return Math.max(0L, ageMillis) / 1000.0;
    }


    private record Snapshot(
            Map<String, Long> outbox,
            long blockedAggregates,
            long blockedEvents,
            double oldestPendingAgeSeconds,
            Map<String, Long> deadLetters
    ) {
    }
}
