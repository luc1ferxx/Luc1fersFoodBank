package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.audit.AuditActor;
import io.github.luc1ferxx.foodbank.entity.OutboxEventEntity;
import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.messaging.DeliveryEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.DeliveryEventPayload;
import io.github.luc1ferxx.foodbank.messaging.EventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.OrderEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.OrderEventItem;
import io.github.luc1ferxx.foodbank.messaging.OrderEventPayload;
import io.github.luc1ferxx.foodbank.messaging.OutboxEventPublisher;
import io.github.luc1ferxx.foodbank.observability.ApplicationMetricsService;
import io.github.luc1ferxx.foodbank.observability.OperationalMetricsBinder;
import io.github.luc1ferxx.foodbank.repository.DeadLetterEventRepository;
import io.github.luc1ferxx.foodbank.repository.OutboxEventRepository;
import io.github.luc1ferxx.foodbank.service.OrderEventOutboxService;
import io.github.luc1ferxx.foodbank.service.OutboxAdminService;
import io.github.luc1ferxx.foodbank.service.OutboxSequenceAllocator;
import io.github.luc1ferxx.foodbank.service.PostgresOutboxSequenceAllocator;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.common.errors.SerializationException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;


import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;
import java.util.stream.LongStream;


/**
 * Per-aggregate event order through the outbox on real PostgreSQL: the sequence each event gets when it is written, and
 * the head-of-line claim that publishes an aggregate's events one at a time in that order, across publisher instances,
 * through failures. Kafka is a mock that records what it acknowledged, in acknowledgement order.
 */
@SpringBootTest
@Testcontainers(disabledWithoutDocker = true)
class OutboxAggregateOrderingPostgresTests {

    private static final int MAX_ATTEMPTS = 3;

    @Container
    static PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("onlineorder")
            .withUsername("postgres")
            .withPassword("secret");


    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.cache.type", () -> "none");
        registry.add("app.kafka.enabled", () -> "false");
        registry.add("app.outbox.publisher-enabled", () -> "false");
        registry.add("app.outbox.max-attempts", () -> String.valueOf(MAX_ATTEMPTS));
        registry.add("app.outbox.batch-size", () -> "7");
        registry.add("app.cleanup.enabled", () -> "false");
        registry.add("app.security.rate-limit.enabled", () -> "false");
    }


    @Autowired
    private OrderEventOutboxService outboxService;

    @Autowired
    private OutboxAdminService outboxAdminService;

    @Autowired
    private OutboxSequenceAllocator sequenceAllocator;

    @Autowired
    private OutboxEventRepository outboxEventRepository;

    @Autowired
    private ApplicationMetricsService metricsService;

    @Autowired
    private DeadLetterEventRepository deadLetterEventRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    private TransactionTemplate transaction;
    private ExecutorService kafkaAcks;

    /**
     * What "Kafka" acknowledged, per aggregate, in acknowledgement order: the sequence of every acknowledged event.
     */
    private final Map<String, List<Long>> acknowledged = new ConcurrentHashMap<>();


    @BeforeEach
    void setup() {
        transaction = new TransactionTemplate(transactionManager);
        kafkaAcks = Executors.newFixedThreadPool(8);
        jdbcTemplate.update("DELETE FROM outbox_events");
        acknowledged.clear();
    }


    @AfterEach
    void tearDown() {
        kafkaAcks.shutdownNow();
    }


    @Test
    void twoPublishersWithInducedFailures_shouldPublishEveryAggregatesEventsOnceAndInSequenceOrder() throws Exception {
        long firstOrder = uniqueAggregateId();
        List<Long> orders = LongStream.range(firstOrder, firstOrder + 40).boxed().toList();
        List<Long> deliveries = LongStream.range(firstOrder, firstOrder + 10).boxed().toList();
        // One transaction per event. Each order's events are written back to back, so a batch of 7 by id holds most of
        // one order and the next batch the rest: without the head-of-line claim the second publisher would send an
        // order's later events while the first still has its earlier ones in flight. The deliveries' events are
        // interleaved with everything else.
        for (Long orderId : orders) {
            for (int step = 0; step < ORDER_LIFECYCLE.length; step++) {
                enqueueInOwnTransaction("order-events", orderId, orderEvent(orderId, step));
            }
            int deliveryStep = orders.indexOf(orderId) / deliveries.size();
            if (deliveryStep < DELIVERY_LIFECYCLE.length) {
                Long deliveryId = deliveries.get(orders.indexOf(orderId) % deliveries.size());
                enqueueInOwnTransaction("delivery-events", deliveryId, deliveryEvent(deliveryId, deliveryStep));
            }
        }
        int events = orders.size() * ORDER_LIFECYCLE.length + deliveries.size() * DELIVERY_LIFECYCLE.length;

        // Every event fails at most once with a record error (rejected by send) and at most once after send (an attempt
        // each, MAX_ATTEMPTS is 3), and any send may time out (no attempt used), so nothing reaches FAILED.
        Map<String, AtomicInteger> recordErrors = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> sendFailures = new ConcurrentHashMap<>();
        AtomicInteger firstPublisherAcks = new AtomicInteger();
        AtomicInteger secondPublisherAcks = new AtomicInteger();
        OutboxEventPublisher first = publisher(kafka(firstPublisherAcks, event ->
                recordErrors.computeIfAbsent(eventId(event), id -> new AtomicInteger()).getAndIncrement() == 0
                        && ThreadLocalRandom.current().nextInt(10) == 0,
                event -> sendFailures.computeIfAbsent(eventId(event), id -> new AtomicInteger()).getAndIncrement() == 0
                        && ThreadLocalRandom.current().nextInt(6) == 0));
        OutboxEventPublisher second = publisher(kafka(secondPublisherAcks, event ->
                recordErrors.computeIfAbsent(eventId(event), id -> new AtomicInteger()).getAndIncrement() == 0
                        && ThreadLocalRandom.current().nextInt(10) == 0,
                event -> sendFailures.computeIfAbsent(eventId(event), id -> new AtomicInteger()).getAndIncrement() == 0
                        && ThreadLocalRandom.current().nextInt(6) == 0));

        runConcurrently(Duration.ofSeconds(90), first, second);

        Assertions.assertEquals(events, countByStatus("PUBLISHED"), "every event published");
        Assertions.assertEquals(0, countByStatus("FAILED"));
        for (Long orderId : orders) {
            Assertions.assertEquals(List.of(1L, 2L, 3L, 4L, 5L), acknowledged.get("ORDER:" + orderId),
                    "order " + orderId + " reached Kafka once per event and in sequence order");
        }
        for (Long deliveryId : deliveries) {
            Assertions.assertEquals(List.of(1L, 2L, 3L), acknowledged.get("DELIVERY:" + deliveryId),
                    "delivery " + deliveryId + " reached Kafka once per event and in sequence order");
        }
        Assertions.assertTrue(firstPublisherAcks.get() > 0 && secondPublisherAcks.get() > 0,
                "both publishers published: " + firstPublisherAcks + " / " + secondPublisherAcks);
        Assertions.assertEquals(events, firstPublisherAcks.get() + secondPublisherAcks.get());
    }


    @Test
    void aFailedHead_shouldHoldBackItsAggregateUntilAnOperatorRetriesIt() throws Exception {
        long blockedOrder = uniqueAggregateId();
        long otherOrder = blockedOrder + 1;
        for (int step = 0; step < 3; step++) {
            enqueueInOwnTransaction("order-events", blockedOrder, orderEvent(blockedOrder, step));
        }
        for (int step = 0; step < 2; step++) {
            enqueueInOwnTransaction("order-events", otherOrder, orderEvent(otherOrder, step));
        }
        Long poisonedHead = outboxEventRepository.findAll().stream()
                .filter(event -> event.aggregateId() == blockedOrder && event.aggregateSequence() == 1L)
                .findFirst()
                .orElseThrow()
                .id();
        Set<String> poisoned = ConcurrentHashMap.newKeySet();
        poisoned.add("ORDER:" + blockedOrder + ":1");
        AtomicInteger acks = new AtomicInteger();
        List<String> sent = Collections.synchronizedList(new ArrayList<>());
        // No random timeouts: each one ends a run, and the retry below gives the aggregate a fixed 4 runs.
        OutboxEventPublisher publisher = publisher(kafka(acks, event -> {
            sent.add(aggregateKey(event) + ":" + sequence(event));
            return false;
        }, event -> poisoned.contains(aggregateKey(event) + ":" + sequence(event)), false));

        for (int run = 0; run < MAX_ATTEMPTS + 2; run++) {
            publisher.publishPendingEvents();
        }

        OutboxEventEntity head = outboxEventRepository.findById(poisonedHead).orElseThrow();
        Assertions.assertEquals("FAILED", head.status());
        Assertions.assertEquals(MAX_ATTEMPTS, head.attempts());
        Assertions.assertEquals(List.of(1L, 2L), acknowledged.get("ORDER:" + otherOrder), "other aggregates flow");
        Assertions.assertNull(acknowledged.get("ORDER:" + blockedOrder));
        Assertions.assertFalse(sent.contains("ORDER:" + blockedOrder + ":2"), "the later events were never sent: " + sent);
        Assertions.assertTrue(outboxService.claimNextBatch().isEmpty(), "nothing of the blocked aggregate is claimable");
        Assertions.assertEquals(1L, outboxEventRepository.countBlockedAggregates());
        Assertions.assertEquals(2L, outboxEventRepository.countBlockedEvents());
        MeterRegistry gauges = outboxGauges();
        Assertions.assertEquals(1.0, gauges.get("onlineorder.outbox.blocked_aggregates").gauge().value());
        Assertions.assertEquals(2.0, gauges.get("onlineorder.outbox.blocked_events").gauge().value());

        poisoned.clear();
        outboxService.retryFailedEvent(poisonedHead);
        for (int run = 0; run < 4; run++) {
            publisher.publishPendingEvents();
        }

        Assertions.assertEquals(List.of(1L, 2L, 3L), acknowledged.get("ORDER:" + blockedOrder));
        Assertions.assertEquals(5, countByStatus("PUBLISHED"));
        Assertions.assertEquals(0L, outboxEventRepository.countBlockedAggregates());
        Assertions.assertEquals(0.0, outboxGauges().get("onlineorder.outbox.blocked_events").gauge().value());
    }


    @Test
    void lateFailuresOfAnExpiredClaim_shouldNotTouchTheEventThatTheClaimTakingItOverPublished() {
        long order = uniqueAggregateId();
        enqueueInOwnTransaction("order-events", order, orderEvent(order, 0));
        enqueueInOwnTransaction("order-events", order, orderEvent(order, 1));
        // Publisher A claims the head; its claim expires mid-batch and publisher B claims and publishes the head.
        OutboxEventEntity claimedByA = single(outboxService.claimNextBatch());
        expireClaims();
        OutboxEventEntity claimedByB = single(outboxService.claimNextBatch());
        Assertions.assertEquals(claimedByA.id(), claimedByB.id());
        Assertions.assertNotEquals(claimedByA.claimToken(), claimedByB.claimToken());
        outboxService.markPublished(claimedByB.claimToken(), List.of(claimedByB.id()));

        // A's results arrive late: a record error with attempts left (it used to put the event back to PENDING, to be
        // sent again), one without (it used to make it FAILED and hold back the aggregate), and a transient failure.
        Assertions.assertEquals(
                OrderEventOutboxService.RetryableFailure.CLAIM_LOST,
                outboxService.markRetryableFailure(claimedByA.claimToken(), claimedByA.id(), "Record rejected")
        );
        jdbcTemplate.update("UPDATE outbox_events SET attempts = ? WHERE id = ?", MAX_ATTEMPTS, claimedByA.id());
        Assertions.assertEquals(
                OrderEventOutboxService.RetryableFailure.CLAIM_LOST,
                outboxService.markRetryableFailure(claimedByA.claimToken(), claimedByA.id(), "Record rejected")
        );
        outboxService.releaseFailedClaims(claimedByA.claimToken(), List.of(claimedByA.id()), "Kafka timed out");

        OutboxEventEntity head = outboxEventRepository.findById(claimedByA.id()).orElseThrow();
        Assertions.assertEquals("PUBLISHED", head.status());
        Assertions.assertNull(head.lastError());
        Assertions.assertNull(head.claimToken());
        Assertions.assertEquals(0L, outboxEventRepository.countBlockedAggregates());
        Assertions.assertEquals(2L, single(outboxService.claimNextBatch()).aggregateSequence(), "the aggregate flows on");
    }


    @Test
    void theReleaseOfAnExpiredClaim_shouldLeaveTheClaimThatTookItOver() {
        long order = uniqueAggregateId();
        enqueueInOwnTransaction("order-events", order, orderEvent(order, 0));
        OutboxEventEntity claimedByA = single(outboxService.claimNextBatch());
        expireClaims();
        OutboxEventEntity claimedByB = single(outboxService.claimNextBatch());

        // A never sent it and gives it back, after its claim expired.
        outboxService.releaseClaims(claimedByA.claimToken(), List.of(claimedByA.id()));

        OutboxEventEntity held = outboxEventRepository.findById(claimedByA.id()).orElseThrow();
        Assertions.assertEquals("PROCESSING", held.status());
        Assertions.assertEquals(claimedByB.claimToken(), held.claimToken());
        Assertions.assertEquals(2, held.attempts(), "no attempt of B's claim was given back");
        Assertions.assertTrue(outboxService.claimNextBatch().isEmpty(), "no third publisher can claim it meanwhile");
        outboxService.markPublished(claimedByB.claimToken(), List.of(claimedByB.id()));
        Assertions.assertEquals("PUBLISHED", outboxEventRepository.findById(claimedByA.id()).orElseThrow().status());
    }


    /**
     * B's claim used the last attempt and is still sending when A's record error arrives: a FAILED written by A would
     * hold back the aggregate and lose B's result.
     */
    @Test
    void aRecordErrorOfAnExpiredClaim_shouldNotFailTheEventTheClaimTakingItOverStillSends() {
        long order = uniqueAggregateId();
        enqueueInOwnTransaction("order-events", order, orderEvent(order, 0));
        OutboxEventEntity claimedByA = single(outboxService.claimNextBatch());
        expireClaims();
        OutboxEventEntity claimedByB = single(outboxService.claimNextBatch());
        jdbcTemplate.update("UPDATE outbox_events SET attempts = ? WHERE id = ?", MAX_ATTEMPTS, claimedByA.id());

        Assertions.assertEquals(
                OrderEventOutboxService.RetryableFailure.CLAIM_LOST,
                outboxService.markRetryableFailure(claimedByA.claimToken(), claimedByA.id(), "Record rejected")
        );

        outboxService.markPublished(claimedByB.claimToken(), List.of(claimedByB.id()));
        Assertions.assertEquals("PUBLISHED", outboxEventRepository.findById(claimedByA.id()).orElseThrow().status());
    }


    /**
     * SKIP LOCKED: a publisher that stalls inside its claim holds up its own events only.
     */
    @Test
    void anEventAnotherPublisherIsClaiming_shouldNotHoldUpTheClaimOfTheOthers() throws Exception {
        long order = uniqueAggregateId();
        enqueueInOwnTransaction("order-events", order, orderEvent(order, 0));
        enqueueInOwnTransaction("order-events", order + 1, orderEvent(order + 1, 0));
        Long first = jdbcTemplate.queryForObject("SELECT MIN(id) FROM outbox_events", Long.class);

        try (ExecutorService stalled = Executors.newSingleThreadExecutor();
             PostgresRowLocks.RowLockHolder claiming = PostgresRowLocks.holdRowLock(
                     stalled, transactionManager, jdbcTemplate, "outbox_events", first)) {
            Assertions.assertEquals(order + 1, single(outboxService.claimNextBatch()).aggregateId());
        }
    }


    @Test
    void outboxAndReplayStatuses_shouldBeLimitedToTheOnesTheCodeWrites() {
        long order = uniqueAggregateId();
        enqueueInOwnTransaction("order-events", order, orderEvent(order, 0));

        Assertions.assertThrows(
                DataIntegrityViolationException.class,
                () -> jdbcTemplate.update("UPDATE outbox_events SET status = 'SENT'")
        );
        Assertions.assertThrows(
                DataIntegrityViolationException.class,
                () -> jdbcTemplate.update(
                        """
                                INSERT INTO dead_letter_events (
                                    source_topic, dead_letter_topic, message_key, payload, error_message,
                                    replay_status, replay_attempts, created_at, updated_at
                                )
                                VALUES ('order-events', 'order-events.DLT', '1', '{}', 'boom', 'DONE', 0, NOW(), NOW())
                                """
                )
        );
    }


    @Test
    void abandoningAFailedHead_shouldReleaseTheLaterEventsOfItsAggregateWithoutEverPublishingIt() {
        long blockedOrder = uniqueAggregateId();
        for (int step = 0; step < 3; step++) {
            enqueueInOwnTransaction("order-events", blockedOrder, orderEvent(blockedOrder, step));
        }
        Long poisonedHead = eventsOf("ORDER", blockedOrder).get(0).id();
        Set<String> poisoned = ConcurrentHashMap.newKeySet();
        poisoned.add("ORDER:" + blockedOrder + ":1");
        AtomicInteger acks = new AtomicInteger();
        OutboxEventPublisher publisher = publisher(kafka(acks, event -> false,
                event -> poisoned.contains(aggregateKey(event) + ":" + sequence(event)), false));
        for (int run = 0; run < MAX_ATTEMPTS; run++) {
            publisher.publishPendingEvents();
        }
        Assertions.assertEquals("FAILED", outboxEventRepository.findById(poisonedHead).orElseThrow().status());
        Assertions.assertEquals(1L, outboxEventRepository.countBlockedAggregates());
        Assertions.assertThrows(BadRequestException.class,
                () -> outboxAdminService.abandonFailedEvent(eventsOf("ORDER", blockedOrder).get(1).id(), "not failed",
                        AuditActor.system()),
                "only a FAILED event can be abandoned");

        outboxAdminService.abandonFailedEvent(poisonedHead, "broker rejects the record for good", AuditActor.system());
        publisher.publishPendingEvents();

        OutboxEventEntity abandoned = outboxEventRepository.findById(poisonedHead).orElseThrow();
        Assertions.assertEquals("ABANDONED", abandoned.status());
        Assertions.assertNotNull(abandoned.lastError(), "the cause is kept");
        Assertions.assertNull(abandoned.publishedAt());
        Assertions.assertEquals(List.of(2L, 3L), acknowledged.get("ORDER:" + blockedOrder),
                "the held-back events follow in order, without the abandoned one");
        Assertions.assertEquals(0L, outboxEventRepository.countBlockedAggregates());
        Assertions.assertEquals(1.0,
                outboxGauges().get("onlineorder.outbox.events").tag("status", "abandoned").gauge().value());
        Assertions.assertThrows(BadRequestException.class, () -> outboxService.retryFailedEvent(poisonedHead),
                "an abandoned event is never sent: it would now overtake its successors");

        Map<String, Object> audit = jdbcTemplate.queryForMap("""
                SELECT action, actor_role, details FROM audit_log
                WHERE target_type = 'OUTBOX_EVENT' AND target_id = ?
                """, String.valueOf(poisonedHead));
        Assertions.assertEquals("outbox_event.abandon", audit.get("action"));
        Assertions.assertEquals("SYSTEM", audit.get("actor_role"));
        var details = objectMapper.readTree((String) audit.get("details"));
        Assertions.assertEquals("broker rejects the record for good", details.get("reason").asString());
        Assertions.assertEquals(2, details.get("released_events").asInt());
        Assertions.assertEquals(1, details.get("aggregate_sequence").asInt());
        Assertions.assertEquals("order.created", details.get("event_type").asString());
    }


    /**
     * The claim returns one event per aggregate, so draining an aggregate's backlog takes one claim per event; the
     * publisher does that within one run instead of one event per publish interval.
     */
    @Test
    void anAggregateWithSeveralWaitingEvents_shouldBeDrainedInOneRunInSequenceOrder() {
        long busyOrder = uniqueAggregateId();
        long otherOrder = busyOrder + 1;
        for (int step = 0; step < ORDER_LIFECYCLE.length; step++) {
            enqueueInOwnTransaction("order-events", busyOrder, orderEvent(busyOrder, step));
        }
        for (int step = 0; step < 2; step++) {
            enqueueInOwnTransaction("order-events", otherOrder, orderEvent(otherOrder, step));
        }
        OutboxEventPublisher publisher = publisher(kafka(new AtomicInteger(), event -> false, event -> false, false));

        publisher.publishPendingEvents();

        Assertions.assertEquals(List.of(1L, 2L, 3L, 4L, 5L), acknowledged.get("ORDER:" + busyOrder));
        Assertions.assertEquals(List.of(1L, 2L), acknowledged.get("ORDER:" + otherOrder));
        Assertions.assertEquals(0L, countUnpublished());
        Assertions.assertFalse(outboxService.hasPendingSuccessor(eventsOf("ORDER", busyOrder).stream()
                .map(OutboxEventEntity::id).toList()));
    }


    @Test
    void concurrentWritersOfOneAggregate_shouldGetUniqueGaplessSequencesInCommitOrder() throws Exception {
        long orderId = uniqueAggregateId();
        int writers = 8;
        int eventsPerWriter = 15;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            List<Future<?>> results = new ArrayList<>();
            for (int writer = 0; writer < writers; writer++) {
                results.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < eventsPerWriter; i++) {
                        transaction.executeWithoutResult(status -> {
                            outboxService.enqueueEvent("order-events", String.valueOf(orderId), orderEvent(orderId, 1));
                            // Hold the transaction open a little: the next writer waits on the counter row meanwhile.
                            sleepQuietly(ThreadLocalRandom.current().nextInt(3));
                        });
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) {
                result.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        List<OutboxEventEntity> events = eventsOf("ORDER", orderId);
        List<Long> expected = LongStream.rangeClosed(1, (long) writers * eventsPerWriter).boxed().toList();
        // Ordered by id, which each writer takes after it got its sequence: commit order is sequence order.
        Assertions.assertEquals(expected, events.stream().map(OutboxEventEntity::aggregateSequence).toList());
        for (OutboxEventEntity event : events) {
            Assertions.assertEquals(event.aggregateSequence(), objectMapper.readTree(event.payload()).get("sequence").asLong());
        }
        Assertions.assertEquals((long) writers * eventsPerWriter, jdbcTemplate.queryForObject(
                "SELECT last_sequence FROM outbox_aggregate_sequences WHERE aggregate_type = 'ORDER' AND aggregate_id = ?",
                Long.class, orderId));
    }


    @Test
    void concurrentFirstEventsOfOneAggregateAndARollback_shouldStillYieldGaplessSequences() throws Exception {
        long deliveryId = uniqueAggregateId();
        int writers = 6;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(writers);
        try {
            List<Future<?>> results = new ArrayList<>();
            for (int writer = 0; writer < writers; writer++) {
                results.add(pool.submit(() -> {
                    start.await();
                    enqueueInOwnTransaction("delivery-events", deliveryId, deliveryEvent(deliveryId, 0));
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) {
                result.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        // A transaction that rolls back after taking a sequence gives it back.
        Assertions.assertThrows(IllegalStateException.class, () -> transaction.executeWithoutResult(status -> {
            outboxService.enqueueEvent("delivery-events", String.valueOf(deliveryId), deliveryEvent(deliveryId, 1));
            throw new IllegalStateException("rolled back");
        }));
        enqueueInOwnTransaction("delivery-events", deliveryId, deliveryEvent(deliveryId, 1));

        Assertions.assertEquals(
                LongStream.rangeClosed(1, writers + 1).boxed().toList(),
                eventsOf("DELIVERY", deliveryId).stream().map(OutboxEventEntity::aggregateSequence).toList()
        );
    }


    @Test
    void onPostgreSQL_theUpsertAllocatorShouldBeUsed() {
        Assertions.assertInstanceOf(PostgresOutboxSequenceAllocator.class, sequenceAllocator);
    }


    @Test
    void enqueueEvent_outsideATransaction_shouldBeRefused() {
        long orderId = uniqueAggregateId();

        Assertions.assertThrows(
                org.springframework.transaction.IllegalTransactionStateException.class,
                () -> outboxService.enqueueEvent("order-events", String.valueOf(orderId), orderEvent(orderId, 0))
        );
        Assertions.assertEquals(List.of(), eventsOf("ORDER", orderId));
    }


    private static final String[][] ORDER_LIFECYCLE = {
            {"order.created", "PLACED"},
            {"order.paid", "PAID"},
            {"order.accepted", "ACCEPTED"},
            {"order.preparing", "PREPARING"},
            {"order.completed", "COMPLETED"},
    };

    private static final String[][] DELIVERY_LIFECYCLE = {
            {"delivery.assigned", "ASSIGNED"},
            {"delivery.picked_up", "PICKED_UP"},
            {"delivery.delivered", "DELIVERED"},
    };

    private static final AtomicLong AGGREGATE_IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000L * 1000L);


    private static long uniqueAggregateId() {
        return AGGREGATE_IDS.addAndGet(1000);
    }


    private static OrderEventEnvelope orderEvent(long orderId, int step) {
        String eventId = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now();
        return new OrderEventEnvelope(
                eventId,
                1,
                ORDER_LIFECYCLE[step][0],
                "ORDER",
                orderId,
                now,
                eventId,
                null,
                new OrderEventPayload(
                        3L,
                        ORDER_LIFECYCLE[step][1],
                        new BigDecimal("10.59"),
                        now,
                        List.of(new OrderEventItem(1L, 2L, 1L, new BigDecimal("10.59"), null, 1, "Whopper Meal", null, null)),
                        1L,
                        null
                )
        );
    }


    private static DeliveryEventEnvelope deliveryEvent(long deliveryId, int step) {
        String eventId = UUID.randomUUID().toString();
        return new DeliveryEventEnvelope(
                eventId,
                1,
                DELIVERY_LIFECYCLE[step][0],
                "DELIVERY",
                deliveryId,
                LocalDateTime.now(),
                eventId,
                null,
                new DeliveryEventPayload(deliveryId, 3L, 1L, 4L, "Alice", DELIVERY_LIFECYCLE[step][1])
        );
    }


    private void enqueueInOwnTransaction(String topic, long key, EventEnvelope envelope) {
        transaction.executeWithoutResult(status -> outboxService.enqueueEvent(topic, String.valueOf(key), envelope));
    }


    /**
     * A KafkaTemplate that acknowledges asynchronously after a short random delay and records each acknowledged event
     * under its aggregate before completing the send.
     *
     * @param recordError  events whose send is rejected right away with a record error (an attempt is used)
     * @param sendFailure  events whose send fails after it was accepted (an attempt is used); any other send may time
     *                     out instead (transient: no attempt is used)
     */
    private KafkaTemplate<String, String> kafka(
            AtomicInteger acks,
            Predicate<String> recordError,
            Predicate<String> sendFailure
    ) {
        return kafka(acks, recordError, sendFailure, true);
    }


    /**
     * @param randomTimeouts whether a send that neither predicate fails may still time out at random
     */
    @SuppressWarnings("unchecked")
    private KafkaTemplate<String, String> kafka(
            AtomicInteger acks,
            Predicate<String> recordError,
            Predicate<String> sendFailure,
            boolean randomTimeouts
    ) {
        KafkaTemplate<String, String> kafka = Mockito.mock(KafkaTemplate.class);
        Mockito.when(kafka.send(Mockito.anyString(), Mockito.anyString(), Mockito.anyString())).thenAnswer(invocation -> {
            String payload = invocation.getArgument(2);
            if (recordError.test(payload)) {
                throw new SerializationException("induced record error");
            }
            boolean fail = sendFailure.test(payload);
            boolean timeOut = randomTimeouts && !fail && ThreadLocalRandom.current().nextInt(8) == 0;
            return CompletableFuture.supplyAsync(() -> {
                sleepQuietly(ThreadLocalRandom.current().nextInt(5));
                if (fail) {
                    throw new IllegalStateException("induced send failure");
                }
                if (timeOut) {
                    throw new TimeoutException("induced delivery timeout");
                }
                acknowledged.computeIfAbsent(aggregateKey(payload), key -> Collections.synchronizedList(new ArrayList<>()))
                        .add(sequence(payload));
                acks.incrementAndGet();
                return (SendResult<String, String>) null;
            }, kafkaAcks);
        });
        return kafka;
    }


    private OutboxEventPublisher publisher(KafkaTemplate<String, String> kafka) {
        return new OutboxEventPublisher(
                kafka,
                Duration.ofSeconds(5),
                7,
                Duration.ofMillis(50),
                Duration.ofSeconds(30),
                Duration.ZERO,
                outboxService,
                metricsService
        );
    }


    /**
     * Runs each publisher on its own thread, over and over, until no event is left unpublished.
     */
    private void runConcurrently(Duration timeout, OutboxEventPublisher... publishers) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(publishers.length);
        try {
            List<Future<?>> runs = new ArrayList<>();
            for (OutboxEventPublisher publisher : publishers) {
                runs.add(pool.submit(() -> {
                    start.await();
                    while (countUnpublished() > 0 && System.nanoTime() < deadline) {
                        publisher.publishPendingEvents();
                        Thread.sleep(1);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> run : runs) {
                run.get(timeout.toSeconds() + 30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }


    private static OutboxEventEntity single(List<OutboxEventEntity> claimed) {
        Assertions.assertEquals(1, claimed.size(), "claimed: " + claimed);
        return claimed.get(0);
    }


    /**
     * Ages every PROCESSING claim past app.outbox.claim-timeout (30s), as a publisher stalled mid-batch would.
     */
    private void expireClaims() {
        jdbcTemplate.update(
                "UPDATE outbox_events SET updated_at = updated_at - INTERVAL '1 hour' WHERE status = 'PROCESSING'"
        );
    }


    private List<OutboxEventEntity> eventsOf(String aggregateType, long aggregateId) {
        return outboxEventRepository.findAll().stream()
                .filter(event -> aggregateType.equals(event.aggregateType()) && event.aggregateId() == aggregateId)
                .sorted(java.util.Comparator.comparing(OutboxEventEntity::id))
                .toList();
    }


    private long countByStatus(String status) {
        return outboxEventRepository.countByStatus(status);
    }


    /**
     * The outbox gauges as a refresh reads them now. A binder of its own: the application's refreshes on its schedule,
     * and one that began before the test's last change could land after this refresh.
     */
    private MeterRegistry outboxGauges() {
        MeterRegistry registry = new SimpleMeterRegistry();
        OperationalMetricsBinder binder =
                new OperationalMetricsBinder(outboxEventRepository, deadLetterEventRepository);
        binder.bindTo(registry);
        binder.refresh();
        return registry;
    }


    private long countUnpublished() {
        Long unpublished = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE status <> 'PUBLISHED'", Long.class);
        return unpublished == null ? 0 : unpublished;
    }


    private String eventId(String payload) {
        return objectMapper.readTree(payload).get("event_id").asString();
    }


    private String aggregateKey(String payload) {
        var event = objectMapper.readTree(payload);
        return event.get("aggregate_type").asString() + ":" + event.get("aggregate_id").asLong();
    }


    private long sequence(String payload) {
        return objectMapper.readTree(payload).get("sequence").asLong();
    }


    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
