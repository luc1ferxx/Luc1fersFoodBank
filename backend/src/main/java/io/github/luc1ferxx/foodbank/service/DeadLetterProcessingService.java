package io.github.luc1ferxx.foodbank.service;


import io.github.luc1ferxx.foodbank.messaging.OrderEventEnvelope;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;


import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;


/**
 * Persists records from the dead-letter topic.
 *
 * <p>An event envelope is identified by its event id. The first time an event is dead-lettered a row is stored;
 * every later dead letter for the same event (a duplicate delivery, or the event failing again after an operator
 * replayed it) updates that row instead of being dropped, so a replay that fails downstream is visible. Payloads
 * that are not envelopes, and envelopes whose event id is longer than the schema's 200 characters, are deduplicated by
 * content hash through the processed-events table.
 *
 * <p>The DLT listener never skips a record, so a record this service cannot store would stall its partition. A
 * tombstone (no value) is stored with an empty payload, and U+0000 as U+FFFD.
 */
@Service
public class DeadLetterProcessingService {

    static final String DEAD_LETTER_CONSUMER = "order-dlt-consumer";

    // event_id's maxLength in event-schemas/common/envelope/v1.json, which counts code points.
    private static final int MAX_EVENT_ID_LENGTH = 200;

    private final DeadLetterEventService deadLetterEventService;
    private final ObjectMapper objectMapper;
    private final ProcessedEventService processedEventService;


    public DeadLetterProcessingService(
            DeadLetterEventService deadLetterEventService,
            ObjectMapper objectMapper,
            ProcessedEventService processedEventService
    ) {
        this.deadLetterEventService = deadLetterEventService;
        this.objectMapper = objectMapper;
        this.processedEventService = processedEventService;
    }


    @Transactional
    public void handle(String sourceTopic, String deadLetterTopic, String messageKey, String payload, String errorMessage) {
        // A tombstone has no value, and the payload column is NOT NULL.
        payload = withoutNul(payload == null ? "" : payload);
        sourceTopic = withoutNul(sourceTopic);
        messageKey = withoutNul(messageKey);
        errorMessage = withoutNul(errorMessage);
        String eventId = eventIdOf(tryReadEnvelope(payload));
        if (eventId != null) {
            if (deadLetterEventService.recordAgainIfKnown(sourceTopic, eventId, errorMessage)) {
                return;
            }
            deadLetterEventService.record(sourceTopic, deadLetterTopic, messageKey, eventId, payload, errorMessage);
            return;
        }

        String dedupKey = "raw:" + sha256(payload);
        if (!processedEventService.markIfUnseen(
                DEAD_LETTER_CONSUMER,
                dedupKey,
                null,
                "dead-letter",
                null,
                null
        )) {
            return;
        }
        deadLetterEventService.record(sourceTopic, deadLetterTopic, messageKey, null, payload, errorMessage);
    }


    private OrderEventEnvelope tryReadEnvelope(String payload) {
        try {
            return objectMapper.readValue(payload, OrderEventEnvelope.class);
        } catch (Exception ignored) {
            return null;
        }
    }


    private String eventIdOf(OrderEventEnvelope envelope) {
        // Jackson decodes the JSON escape for NUL into a real one.
        String eventId = envelope == null ? null : withoutNul(envelope.eventId());
        // A longer id breaks the schema, and one of a few kB is too long for the btree index on event_id.
        if (eventId == null || eventId.isBlank() || eventId.codePointCount(0, eventId.length()) > MAX_EVENT_ID_LENGTH) {
            return null;
        }
        return eventId.trim();
    }


    // PostgreSQL text cannot hold U+0000, and a record this listener cannot store would stall its partition.
    private static String withoutNul(String value) {
        return value == null ? null : value.replace('\u0000', '\uFFFD');
    }


    private String sha256(String payload) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }
}
