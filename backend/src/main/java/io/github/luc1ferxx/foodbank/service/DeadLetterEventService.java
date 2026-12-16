package io.github.luc1ferxx.foodbank.service;


import io.github.luc1ferxx.foodbank.audit.AuditActions;
import io.github.luc1ferxx.foodbank.audit.AuditActor;
import io.github.luc1ferxx.foodbank.audit.AuditLogService;
import io.github.luc1ferxx.foodbank.messaging.ReplayReference;
import io.github.luc1ferxx.foodbank.entity.DeadLetterEventEntity;
import io.github.luc1ferxx.foodbank.observability.ApplicationMetricsService;
import io.github.luc1ferxx.foodbank.repository.DeadLetterEventRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;


import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;


@Service
public class DeadLetterEventService {

    static final String REPLAY_STATUS_PENDING = "PENDING";
    static final String REPLAY_STATUS_REPLAYING = "REPLAYING";
    static final String REPLAY_STATUS_REPLAYED = "REPLAYED";
    static final String REPLAY_STATUS_REPLAY_FAILED = "REPLAY_FAILED";
    static final String DEAD_LETTERED_AGAIN_PREFIX = "Dead-lettered again after replay: ";

    private static final Logger LOGGER = LoggerFactory.getLogger(DeadLetterEventService.class);

    private final DeadLetterEventRepository deadLetterEventRepository;
    private final ApplicationMetricsService metricsService;
    private final AuditLogService auditLog;


    public DeadLetterEventService(
            DeadLetterEventRepository deadLetterEventRepository,
            ApplicationMetricsService metricsService,
            AuditLogService auditLog
    ) {
        this.deadLetterEventRepository = deadLetterEventRepository;
        this.metricsService = metricsService;
        this.auditLog = auditLog;
    }


    public void record(
            String sourceTopic,
            String deadLetterTopic,
            String messageKey,
            String eventId,
            String payload,
            String errorMessage
    ) {
        LocalDateTime now = LocalDateTime.now();
        deadLetterEventRepository.save(new DeadLetterEventEntity(
                null,
                sourceTopic,
                deadLetterTopic,
                messageKey,
                eventId,
                payload,
                abbreviate(errorMessage),
                REPLAY_STATUS_PENDING,
                0,
                null,
                null,
                now,
                now
        ));
        metricsService.recordDeadLetterStored(sourceTopic);
    }


    /**
     * Updates the dead letter already stored for {@code eventId} with the error of this repeat. Returns false when
     * no dead letter is stored for the event, in which case the caller records a new one.
     */
    public boolean recordAgainIfKnown(String sourceTopic, String eventId, String errorMessage) {
        DeadLetterEventEntity existing = deadLetterEventRepository.findLatestByEventId(eventId);
        if (existing == null) {
            return false;
        }
        // Untagged records are original deliveries. They never own a later replay's state.
        update(existing, 0, sourceTopic, errorMessage);
        return true;
    }


    public boolean recordReplayFailure(ReplayReference reference, String sourceTopic, String deadLetterTopic,
                                       String messageKey, String eventId, String payload, String errorMessage) {
        DeadLetterEventEntity existing = deadLetterEventRepository.findById(reference.id()).orElse(null);
        if (existing == null) {
            return false;
        }
        String key = existing.messageKey();
        String sentKey = key == null || key.isBlank() ? null : key.trim();
        if (!Objects.equals(existing.sourceTopic(), sourceTopic)
                || !Objects.equals(existing.deadLetterTopic(), deadLetterTopic)
                || !Objects.equals(sentKey, messageKey)
                || !existing.payload().equals(payload)) {
            ignored(existing, reference.attempt(), "mismatched_record");
            // Let a genuinely different event enter the ordinary DLT path. Do not process the same
            // event twice or let a mismatched header fall through to an unguarded error update.
            return existing.payload().equals(payload) || (eventId != null && eventId.equals(existing.eventId()));
        }
        update(existing, reference.attempt(), sourceTopic, errorMessage);
        return true;
    }


    private void update(DeadLetterEventEntity existing, int attempt, String sourceTopic, String errorMessage) {
        String error = abbreviate(errorMessage);
        int updated = deadLetterEventRepository.markDeadLetteredAgain(
                existing.id(),
                attempt,
                REPLAY_STATUS_REPLAYED,
                REPLAY_STATUS_REPLAYING,
                REPLAY_STATUS_REPLAY_FAILED,
                error,
                abbreviate(DEAD_LETTERED_AGAIN_PREFIX + (error == null ? "no error message" : error)),
                LocalDateTime.now()
        );
        if (updated == 0) {
            ignored(existing, attempt, attempt == 0 ? "unattributed" : "different_attempt");
        } else if (attempt > 0) {
            LOGGER.warn(
                    "Dead-letter event {} (event id {}) was dead-lettered again after its replay: {}",
                    existing.id(),
                    existing.eventId(),
                    error
            );
        }
        metricsService.recordDeadLetterStored(sourceTopic);
    }


    private void ignored(DeadLetterEventEntity existing, int attempt, String reason) {
        auditLog.record(AuditActor.system(), AuditActions.DEAD_LETTER_FAILURE_IGNORED,
                AuditActions.TARGET_DEAD_LETTER_EVENT, existing.id(),
                Map.of("received_attempt", attempt, "observed_attempt", existing.replayAttempts(), "reason", reason));
    }


    private String abbreviate(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.length() > 1000 ? value.substring(0, 1000) : value;
    }
}
