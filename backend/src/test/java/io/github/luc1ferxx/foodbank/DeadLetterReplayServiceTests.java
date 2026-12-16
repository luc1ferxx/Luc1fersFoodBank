package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.audit.AuditActions;
import io.github.luc1ferxx.foodbank.audit.AuditActor;
import io.github.luc1ferxx.foodbank.audit.AuditLogService;
import io.github.luc1ferxx.foodbank.entity.DeadLetterEventEntity;
import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.exception.ResourceNotFoundException;
import io.github.luc1ferxx.foodbank.model.DeadLetterReplayDto;
import io.github.luc1ferxx.foodbank.observability.ApplicationMetricsService;
import io.github.luc1ferxx.foodbank.repository.DeadLetterEventRepository;
import io.github.luc1ferxx.foodbank.service.DeadLetterReplayService;
import org.junit.jupiter.api.Assertions;
import io.github.luc1ferxx.foodbank.messaging.ReplayReference;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;


import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;


@ExtendWith(MockitoExtension.class)
class DeadLetterReplayServiceTests {

    private static final String TOPIC = "order-events";
    private static final String KEY = "order-7";
    private static final String PAYLOAD = "{\"event_id\":\"evt-7\"}";

    @Mock
    private KafkaTemplate<String, String> kafkaTemplate;

    @Mock
    private DeadLetterEventRepository deadLetterEventRepository;

    @Mock
    private ApplicationMetricsService metricsService;

    @Mock
    private AuditLogService auditLogService;


    @Test
    void replay_shouldRepublishPendingDeadLetter() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity claimed = buildEvent("REPLAYING", 1, null, null, TOPIC);
        DeadLetterEventEntity replayed = buildEvent("REPLAYED", 1, LocalDateTime.of(2026, 4, 4, 12, 5), null, TOPIC);
        DeadLetterReplayService service = service(new RecordingTransactions());

        Mockito.when(deadLetterEventRepository.findById(7L))
                .thenReturn(Optional.of(pending), Optional.of(claimed), Optional.of(replayed));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L),
                Mockito.eq("REPLAYING"),
                Mockito.eq("PENDING"),
                Mockito.eq("REPLAY_FAILED"),
                Mockito.any(LocalDateTime.class),
                Mockito.any(LocalDateTime.class)
        )).thenReturn(1);
        Mockito.when(kafkaTemplate.send(Mockito.<ProducerRecord<String, String>>any())).thenAnswer(call -> {
            ProducerRecord<String, String> record = call.getArgument(0);
            Assertions.assertEquals(TOPIC, record.topic());
            Assertions.assertEquals(KEY, record.key());
            Assertions.assertEquals(PAYLOAD, record.value());
            Assertions.assertEquals(new ReplayReference(7, 1),
                    ReplayReference.decode(record.headers().lastHeader(ReplayReference.HEADER).value()));
            return CompletableFuture.completedFuture(null);
        });
        Mockito.when(deadLetterEventRepository.markReplayed(
                Mockito.eq(7L),
                Mockito.eq("REPLAYED"),
                Mockito.eq("REPLAYING"),
                Mockito.anyInt(),
                Mockito.any(LocalDateTime.class),
                Mockito.any(LocalDateTime.class)
        )).thenReturn(1);

        DeadLetterReplayDto dto = service.replay(7L);

        Assertions.assertEquals("REPLAYED", dto.replayStatus());
        Assertions.assertEquals(1, dto.replayAttempts());
        Mockito.verify(metricsService).recordDeadLetterReplay(true);
        Mockito.verify(deadLetterEventRepository, Mockito.never()).markReplayFailed(
                Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.anyString()
        );
    }


    @Test
    void replay_shouldFenceTheMarksOnTheClaimsAttemptNumber() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity claimed = buildEvent("REPLAYING", 1, null, null, TOPIC);
        DeadLetterEventEntity replayed = buildEvent("REPLAYED", 1, LocalDateTime.of(2026, 4, 4, 12, 5), null, TOPIC);
        DeadLetterReplayService service = service(new RecordingTransactions());
        ArgumentCaptor<LocalDateTime> claimedAt = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<LocalDateTime> staleBefore = ArgumentCaptor.forClass(LocalDateTime.class);
        ArgumentCaptor<Integer> guardedAttempt = ArgumentCaptor.forClass(Integer.class);

        Mockito.when(deadLetterEventRepository.findById(7L))
                .thenReturn(Optional.of(pending), Optional.of(claimed), Optional.of(replayed));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.eq("REPLAYING"), Mockito.eq("PENDING"), Mockito.eq("REPLAY_FAILED"),
                staleBefore.capture(), claimedAt.capture()
        )).thenReturn(1);
        Mockito.when(kafkaTemplate.send(Mockito.<ProducerRecord<String, String>>any())).thenReturn(CompletableFuture.completedFuture(null));
        Mockito.when(deadLetterEventRepository.markReplayed(
                Mockito.eq(7L), Mockito.eq("REPLAYED"), Mockito.eq("REPLAYING"), guardedAttempt.capture(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(1);

        service.replay(7L);

        Assertions.assertEquals(claimed.replayAttempts(), guardedAttempt.getValue(), "the mark must be fenced on the claim's attempt");
        Assertions.assertEquals(claimedAt.getValue().minusSeconds(30), staleBefore.getValue());
    }


    @Test
    void replay_shouldReturnTheCurrentRowWhenTheClaimNoLongerBelongsToItAfterASuccessfulSend() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity claimed = buildEvent("REPLAYING", 1, null, null, TOPIC);
        DeadLetterEventEntity deadLetteredAgain = buildEvent("REPLAY_FAILED", 1, LocalDateTime.of(2026, 4, 4, 12, 5), "failed again", TOPIC);
        DeadLetterReplayService service = service(new RecordingTransactions());

        Mockito.when(deadLetterEventRepository.findById(7L))
                .thenReturn(Optional.of(pending), Optional.of(claimed), Optional.of(deadLetteredAgain));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(1);
        Mockito.when(kafkaTemplate.send(Mockito.<ProducerRecord<String, String>>any())).thenReturn(CompletableFuture.completedFuture(null));
        Mockito.when(deadLetterEventRepository.markReplayed(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(0);

        DeadLetterReplayDto dto = service.replay(7L);

        Assertions.assertEquals("REPLAY_FAILED", dto.replayStatus());
        Assertions.assertEquals("failed again", dto.lastReplayError());
        Mockito.verify(deadLetterEventRepository, Mockito.never()).markReplayFailed(
                Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.anyString()
        );
    }


    @Test
    void replay_shouldStillFailWhenALateFailureFindsTheRowClaimedByAnotherReplay() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity claimed = buildEvent("REPLAYING", 1, null, null, TOPIC);
        DeadLetterReplayService service = service(new RecordingTransactions());

        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.of(pending), Optional.of(claimed));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(1);
        Mockito.when(kafkaTemplate.send(Mockito.<ProducerRecord<String, String>>any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("Kafka unavailable")));
        Mockito.when(deadLetterEventRepository.markReplayFailed(
                Mockito.eq(7L), Mockito.eq("REPLAY_FAILED"), Mockito.eq("REPLAYING"),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.anyString()
        )).thenReturn(0);

        Assertions.assertThrows(IllegalStateException.class, () -> service.replay(7L));

        Mockito.verify(metricsService).recordDeadLetterReplay(false);
        Mockito.verify(deadLetterEventRepository, Mockito.never()).markReplayed(
                Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        );
    }


    @Test
    void constructor_shouldRejectAClaimTimeoutThatDoesNotExceedTheReplayTimeout() {
        Assertions.assertThrows(IllegalArgumentException.class, () -> new DeadLetterReplayService(
                Duration.ofSeconds(5),
                Duration.ofSeconds(5),
                kafkaTemplate,
                deadLetterEventRepository,
                metricsService,
                new RecordingTransactions(),
                auditLogService
        ));
    }


    @Test
    void replay_shouldNeverSendToKafkaInsideADatabaseTransaction() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity claimed = buildEvent("REPLAYING", 1, null, null, TOPIC);
        DeadLetterEventEntity replayed = buildEvent("REPLAYED", 1, LocalDateTime.of(2026, 4, 4, 12, 5), null, TOPIC);
        RecordingTransactions transactions = new RecordingTransactions();
        DeadLetterReplayService service = service(transactions);
        List<Integer> transactionDepthDuringSend = new ArrayList<>();
        List<String> order = new ArrayList<>();

        Mockito.when(deadLetterEventRepository.findById(7L))
                .thenReturn(Optional.of(pending), Optional.of(claimed), Optional.of(replayed));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenAnswer(invocation -> {
            order.add("claim");
            return 1;
        });
        Mockito.when(kafkaTemplate.send(Mockito.<ProducerRecord<String, String>>any())).thenAnswer(invocation -> {
            order.add("send");
            transactionDepthDuringSend.add(transactions.depth);
            return CompletableFuture.completedFuture(null);
        });
        Mockito.when(deadLetterEventRepository.markReplayed(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenAnswer(invocation -> {
            order.add("markReplayed");
            return 1;
        });

        service.replay(7L);

        Assertions.assertEquals(List.of(0), transactionDepthDuringSend, "the Kafka send ran inside a transaction");
        Assertions.assertEquals(List.of("claim", "send", "markReplayed"), order);
        Assertions.assertEquals(2, transactions.started, "claim and mark must be separate transactions");
        Assertions.assertEquals(List.of("claimForReplay"), transactions.callsIn(0));
        Assertions.assertEquals(List.of("markReplayed"), transactions.callsIn(1));
    }


    @Test
    void replay_shouldRecordTheFailureOutsideTheClaimTransactionWhenKafkaSendFails() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity claimed = buildEvent("REPLAYING", 1, null, null, TOPIC);
        RecordingTransactions transactions = new RecordingTransactions();
        DeadLetterReplayService service = service(transactions);

        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.of(pending), Optional.of(claimed));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(1);
        Mockito.when(kafkaTemplate.send(Mockito.<ProducerRecord<String, String>>any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("Kafka unavailable")));
        Mockito.when(deadLetterEventRepository.markReplayFailed(
                Mockito.eq(7L),
                Mockito.eq("REPLAY_FAILED"),
                Mockito.eq("REPLAYING"),
                Mockito.anyInt(),
                Mockito.any(LocalDateTime.class),
                Mockito.contains("Kafka unavailable")
        )).thenReturn(1);

        IllegalStateException ex = Assertions.assertThrows(IllegalStateException.class, () -> service.replay(7L));

        Assertions.assertTrue(ex.getMessage().contains("Unable to replay dead-letter event"));
        Mockito.verify(metricsService).recordDeadLetterReplay(false);
        Mockito.verify(deadLetterEventRepository, Mockito.never()).markReplayed(
                Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        );
        Assertions.assertEquals(2, transactions.started);
        Assertions.assertEquals(List.of("markReplayFailed"), transactions.callsIn(1));
    }


    @Test
    void replay_shouldReturnExistingResultWhenAlreadyReplayed() {
        DeadLetterEventEntity event = buildEvent("REPLAYED", 1, LocalDateTime.of(2026, 4, 4, 12, 5), null, TOPIC);
        DeadLetterReplayService service = service(new RecordingTransactions());

        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.of(event));

        DeadLetterReplayDto dto = service.replay(7L);

        Assertions.assertEquals("REPLAYED", dto.replayStatus());
        Mockito.verify(metricsService).recordDeadLetterReplay(true);
        Mockito.verifyNoInteractions(kafkaTemplate);
        Mockito.verify(deadLetterEventRepository, Mockito.never()).claimForReplay(
                Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        );
        Mockito.verify(deadLetterEventRepository, Mockito.never()).markReplayed(
                Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        );
    }


    @Test
    void replay_shouldRejectAReplayThatIsAlreadyInProgress() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity inFlight = buildEvent("REPLAYING", 1, null, null, TOPIC);
        DeadLetterReplayService service = service(new RecordingTransactions());

        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.of(pending), Optional.of(inFlight));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(0);

        Assertions.assertThrows(ConflictException.class, () -> service.replay(7L));

        Mockito.verifyNoInteractions(kafkaTemplate, metricsService);
        Mockito.verify(deadLetterEventRepository, Mockito.never()).markReplayFailed(
                Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.anyString()
        );
    }


    @Test
    void replay_shouldNotResendWhenAnotherReplayFinishedBetweenTheReadAndTheClaim() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity replayed = buildEvent("REPLAYED", 1, LocalDateTime.of(2026, 4, 4, 12, 5), null, TOPIC);
        DeadLetterReplayService service = service(new RecordingTransactions());

        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.of(pending), Optional.of(replayed));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(0);

        DeadLetterReplayDto dto = service.replay(7L);

        Assertions.assertEquals("REPLAYED", dto.replayStatus());
        Mockito.verifyNoInteractions(kafkaTemplate);
    }


    @Test
    void replay_shouldRejectDeadLetterWithoutSourceTopic() {
        DeadLetterEventEntity event = buildEvent("PENDING", 0, null, null, null);
        DeadLetterReplayService service = service(new RecordingTransactions());

        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.of(event));

        Assertions.assertThrows(BadRequestException.class, () -> service.replay(7L));
        Mockito.verifyNoInteractions(kafkaTemplate, metricsService);
        Mockito.verify(deadLetterEventRepository, Mockito.never()).claimForReplay(
                Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        );
    }


    @Test
    void replay_shouldReportMissingDeadLetterAsNotFound() {
        DeadLetterReplayService service = service(new RecordingTransactions());

        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.empty());

        Assertions.assertThrows(ResourceNotFoundException.class, () -> service.replay(7L));
        Mockito.verifyNoInteractions(kafkaTemplate, metricsService);
        Mockito.verify(deadLetterEventRepository, Mockito.never()).markReplayFailed(
                Mockito.anyLong(), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.anyString()
        );
    }


    @Test
    void replay_shouldAuditASuccessfulReplayInTheTransactionThatRecordsIt() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity claimed = buildEvent("REPLAYING", 1, null, null, TOPIC);
        DeadLetterEventEntity replayed = buildEvent("REPLAYED", 1, LocalDateTime.of(2026, 4, 4, 12, 5), null, TOPIC);
        RecordingTransactions transactions = new RecordingTransactions();
        DeadLetterReplayService service = service(transactions);
        List<String> auditedIn = recordAuditTransaction(transactions);

        Mockito.when(deadLetterEventRepository.findById(7L))
                .thenReturn(Optional.of(pending), Optional.of(claimed), Optional.of(replayed));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(1);
        Mockito.when(kafkaTemplate.send(Mockito.<ProducerRecord<String, String>>any())).thenReturn(CompletableFuture.completedFuture(null));
        Mockito.when(deadLetterEventRepository.markReplayed(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(1);

        service.replay(7L, AuditActor.admin(9L));

        Map<String, ?> details = auditedDetails(AuditActor.admin(9L));
        Assertions.assertEquals("REPLAYED", details.get("outcome"));
        Assertions.assertEquals(1, details.get("attempt"));
        Assertions.assertEquals(true, details.get("recorded"));
        Assertions.assertEquals("evt-7", details.get("event_id"));
        // In the second (outcome) transaction, next to markReplayed.
        Assertions.assertEquals(List.of("transaction 2"), auditedIn);
    }


    @Test
    void replay_shouldAuditAFailedReplayWithItsError() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity claimed = buildEvent("REPLAYING", 1, null, null, TOPIC);
        RecordingTransactions transactions = new RecordingTransactions();
        DeadLetterReplayService service = service(transactions);
        List<String> auditedIn = recordAuditTransaction(transactions);

        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.of(pending), Optional.of(claimed));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(1);
        Mockito.when(kafkaTemplate.send(Mockito.<ProducerRecord<String, String>>any()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("Kafka unavailable")));
        Mockito.when(deadLetterEventRepository.markReplayFailed(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(),
                Mockito.anyInt(), Mockito.any(LocalDateTime.class), Mockito.anyString()
        )).thenReturn(1);

        Assertions.assertThrows(IllegalStateException.class, () -> service.replay(7L, AuditActor.admin(9L)));

        Map<String, ?> details = auditedDetails(AuditActor.admin(9L));
        Assertions.assertEquals("REPLAY_FAILED", details.get("outcome"));
        Assertions.assertEquals(1, details.get("attempt"));
        Assertions.assertTrue(String.valueOf(details.get("error")).contains("Kafka unavailable"));
        Assertions.assertEquals(List.of("transaction 2"), auditedIn);
    }


    @Test
    void replay_ofAnAlreadyReplayedEvent_shouldAuditThatNothingWasSent() {
        DeadLetterEventEntity event = buildEvent("REPLAYED", 1, LocalDateTime.of(2026, 4, 4, 12, 5), null, TOPIC);
        RecordingTransactions transactions = new RecordingTransactions();
        DeadLetterReplayService service = service(transactions);
        List<String> auditedIn = recordAuditTransaction(transactions);
        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.of(event));

        service.replay(7L);

        Map<String, ?> details = auditedDetails(AuditActor.system());
        Assertions.assertEquals("ALREADY_REPLAYED", details.get("outcome"));
        Assertions.assertNull(details.get("attempt"));
        Assertions.assertEquals(List.of("transaction 1"), auditedIn);
        Mockito.verifyNoInteractions(kafkaTemplate);
    }


    @Test
    void refusedReplays_shouldNotBeAudited() {
        DeadLetterEventEntity pending = buildEvent("PENDING", 0, null, null, TOPIC);
        DeadLetterEventEntity inFlight = buildEvent("REPLAYING", 1, null, null, TOPIC);
        DeadLetterReplayService service = service(new RecordingTransactions());
        Mockito.when(deadLetterEventRepository.findById(7L)).thenReturn(Optional.of(pending), Optional.of(inFlight));
        Mockito.when(deadLetterEventRepository.claimForReplay(
                Mockito.eq(7L), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(),
                Mockito.any(LocalDateTime.class), Mockito.any(LocalDateTime.class)
        )).thenReturn(0);
        Mockito.when(deadLetterEventRepository.findById(8L)).thenReturn(Optional.empty());

        Assertions.assertThrows(ConflictException.class, () -> service.replay(7L, AuditActor.admin(9L)));
        Assertions.assertThrows(ResourceNotFoundException.class, () -> service.replay(8L, AuditActor.admin(9L)));

        Mockito.verifyNoInteractions(auditLogService);
    }


    /**
     * Records in which transaction (by number) each audit entry was written; fails the test if one is written outside
     * a transaction.
     */
    private List<String> recordAuditTransaction(RecordingTransactions transactions) {
        List<String> auditedIn = new ArrayList<>();
        Mockito.doAnswer(invocation -> {
            Assertions.assertTrue(transactions.depth > 0, "the audit entry was written outside a transaction");
            auditedIn.add("transaction " + transactions.started);
            return null;
        }).when(auditLogService).record(Mockito.any(), Mockito.anyString(), Mockito.anyString(), Mockito.any(), Mockito.any());
        return auditedIn;
    }


    @SuppressWarnings("unchecked")
    private Map<String, ?> auditedDetails(AuditActor actor) {
        ArgumentCaptor<Map<String, ?>> details = ArgumentCaptor.forClass(Map.class);
        Mockito.verify(auditLogService).record(
                Mockito.eq(actor),
                Mockito.eq(AuditActions.DEAD_LETTER_REPLAY),
                Mockito.eq(AuditActions.TARGET_DEAD_LETTER_EVENT),
                Mockito.eq(7L),
                details.capture()
        );
        return details.getValue();
    }


    private DeadLetterReplayService service(TransactionOperations transactionOperations) {
        return new DeadLetterReplayService(
                Duration.ofSeconds(5),
                Duration.ofSeconds(30),
                kafkaTemplate,
                deadLetterEventRepository,
                metricsService,
                transactionOperations,
                auditLogService
        );
    }


    private DeadLetterEventEntity buildEvent(
            String replayStatus,
            int replayAttempts,
            LocalDateTime replayedAt,
            String lastReplayError,
            String sourceTopic
    ) {
        return new DeadLetterEventEntity(
                7L,
                sourceTopic,
                "order-events.dlt",
                KEY,
                "evt-7",
                PAYLOAD,
                "processing failed",
                replayStatus,
                replayAttempts,
                replayedAt,
                lastReplayError,
                LocalDateTime.of(2026, 4, 4, 12, 0),
                LocalDateTime.of(2026, 4, 4, 12, 0)
        );
    }


    /**
     * Stands in for the TransactionTemplate: runs the callback inline while tracking how many transactions were
     * started, how deeply nested the current call is, and which repository writes each transaction performed.
     */
    private final class RecordingTransactions implements TransactionOperations {

        private int depth;
        private int started;
        private int invocationsBefore;
        private final List<List<String>> callsPerTransaction = new ArrayList<>();


        @Override
        public <T> T execute(TransactionCallback<T> action) {
            begin();
            try {
                return action.doInTransaction(null);
            } finally {
                end();
            }
        }


        @Override
        public void executeWithoutResult(Consumer<TransactionStatus> action) {
            begin();
            try {
                action.accept(null);
            } finally {
                end();
            }
        }


        List<String> callsIn(int transactionIndex) {
            return callsPerTransaction.get(transactionIndex);
        }


        private void begin() {
            if (depth == 0) {
                started++;
                callsPerTransaction.add(new ArrayList<>());
                invocationsBefore = repositoryInvocations().size();
            }
            depth++;
        }


        private void end() {
            depth--;
            if (depth == 0) {
                List<String> calls = callsPerTransaction.get(callsPerTransaction.size() - 1);
                repositoryInvocations().stream()
                        .skip(invocationsBefore)
                        .map(invocation -> invocation.getMethod().getName())
                        .filter(name -> name.startsWith("claim") || name.startsWith("mark"))
                        .forEach(calls::add);
            }
        }


        private List<org.mockito.invocation.Invocation> repositoryInvocations() {
            return new ArrayList<>(Mockito.mockingDetails(deadLetterEventRepository).getInvocations());
        }
    }
}
