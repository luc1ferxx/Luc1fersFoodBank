package io.github.luc1ferxx.foodbank;


import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.utility.DockerImageName;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;


import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;


@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureRestTestClient
// Closed after the class, so its Kafka consumers cannot join the groups of a later class's broker on a reused port.
@DirtiesContext
class ContainerizedOrderFlowTests {

    @Container
    static PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("onlineorder")
            .withUsername("postgres")
            .withPassword("secret");

    @Container
    static GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    @Container
    static KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka-native:3.8.0"));

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @Autowired
    private MeterRegistry meterRegistry;


    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("spring.cache.type", () -> "redis");
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/demo");
        registry.add("app.kafka.enabled", () -> "true");
        registry.add("app.outbox.publisher-enabled", () -> "true");
        registry.add("app.outbox.publish-interval", () -> "500ms");
        registry.add("app.security.rate-limit.enabled", () -> "true");
        registry.add("app.kafka.listener-backoff", () -> "200ms");
        registry.add("app.kafka.listener-retries", () -> "1");
        registry.add("spring.kafka.consumer.group-id", () -> "onlineorder-it");
    }


    @Test
    void fullOrderFlow_shouldWorkAcrossPostgresRedisKafka() {
        EntityExchangeResult<Map> health = restTestClient.get()
                .uri(url("/actuator/health"))
                .exchange()
                .returnResult(Map.class);
        Assertions.assertEquals(HttpStatus.OK, health.getStatus());
        Assertions.assertEquals("UP", health.getResponseBody().get("status"));

        EntityExchangeResult<String> loginResponse = login();
        String sessionCookie = extractSessionCookie(loginResponse);
        Assertions.assertNotNull(sessionCookie);
        Assertions.assertNotNull(loginResponse.getResponseHeaders().getFirst("X-Trace-Id"));

        HttpHeaders authHeaders = jsonHeaders(sessionCookie);
        restTestClient.post()
                .uri(url("/cart"))
                .headers(requestHeaders -> requestHeaders.addAll(authHeaders))
                .body(Map.of("menu_id", 1))
                .exchange();

        HttpHeaders checkoutHeaders = jsonHeaders(sessionCookie);
        checkoutHeaders.set("Idempotency-Key", "it-order-1");
        EntityExchangeResult<Map> checkoutResponse = restTestClient.post()
                .uri(url("/payments/checkout"))
                .headers(requestHeaders -> requestHeaders.addAll(checkoutHeaders))
                .body(Map.of(
                        "cardholder_name", "Demo User",
                        "card_number", "4242 4242 4242 4242",
                        "expiry", "12/30",
                        "cvv", "123"
                ))
                .exchange()
                .returnResult(Map.class);
        Assertions.assertEquals(HttpStatus.OK, checkoutResponse.getStatus());
        Assertions.assertEquals("PAID", checkoutResponse.getResponseBody().get("status"));
        Long orderId = ((Number) checkoutResponse.getResponseBody().get("id")).longValue();

        EntityExchangeResult<String> metricsResponse = restTestClient.get()
                .uri(url("/actuator/metrics/jvm.memory.used"))
                .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(sessionCookie)))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.OK, metricsResponse.getStatus());
        Assertions.assertTrue(metricsResponse.getResponseBody().contains("measurements"));

        HttpHeaders statusHeaders = jsonHeaders(sessionCookie);
        statusHeaders.set("Idempotency-Key", "it-status-1");
        EntityExchangeResult<Map> transitionResponse = restTestClient.patch()
                .uri(url("/orders/" + orderId + "/status"))
                .headers(requestHeaders -> requestHeaders.addAll(statusHeaders))
                .body(Map.of("status", "ACCEPTED"))
                .exchange()
                .returnResult(Map.class);
        Assertions.assertEquals(HttpStatus.OK, transitionResponse.getStatus());
        Assertions.assertEquals("ACCEPTED", transitionResponse.getResponseBody().get("status"));

        await(Duration.ofSeconds(15), () -> {
            EntityExchangeResult<List> notificationsResponse = restTestClient.get()
                    .uri(url("/notifications"))
                    .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(sessionCookie)))
                    .exchange()
                    .returnResult(List.class);
            if (notificationsResponse.getStatus() != HttpStatus.OK || notificationsResponse.getResponseBody() == null) {
                return false;
            }
            for (Object notification : notificationsResponse.getResponseBody()) {
                if (notification instanceof Map<?, ?> map
                        && "order.accepted".equals(map.get("event_type"))) {
                    return true;
                }
            }
            return false;
        });
    }


    /**
     * A record that breaks its contract fails the same way on every attempt, so each of the four consumer groups on the
     * order topic dead-letters it on its first attempt (listener-retries is 1 here) and the stored dead letter carries
     * the violations.
     */
    @Test
    void schemaInvalidEvent_shouldBeDeadLetteredByEveryGroupWithoutRetriesAndKeepTheViolation() throws Exception {
        String eventId = "invalid-" + System.nanoTime();
        String payload = """
                {"event_id":"%s","event_version":1,"event_type":"order.paid","aggregate_type":"ORDER",
                 "aggregate_id":424242,"sequence":1,"occurred_at":"2026-04-25T12:00:00",
                 "data":{"status":"PAID","total_price":10.59,"created_at":"2026-04-25T12:00:00","items":[]}}
                """.formatted(eventId);

        kafkaTemplate.send("order-events", "424242", payload).get(30, TimeUnit.SECONDS);

        await(Duration.ofSeconds(60), () -> consumerViolations() >= 4 && !jdbcTemplate.queryForList(
                "SELECT id FROM dead_letter_events WHERE event_id = ?", Long.class, eventId).isEmpty());
        String errorMessage = jdbcTemplate.queryForObject(
                "SELECT error_message FROM dead_letter_events WHERE event_id = ?", String.class, eventId);
        Assertions.assertTrue(errorMessage.contains("violates its event schema"), errorMessage);
        Assertions.assertTrue(errorMessage.contains("customer_id"), errorMessage);
        // A retried record would be read (and counted) again after the 200ms listener backoff.
        Thread.sleep(1500);
        Assertions.assertEquals(4.0, consumerViolations());
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM merchant_orders WHERE order_id = 424242", Integer.class));
    }


    private double consumerViolations() {
        return meterRegistry.find("onlineorder.events.schema_violations")
                .tags("side", "consumer", "topic", "order-events", "event_type", "order.paid")
                .counters()
                .stream()
                .mapToDouble(Counter::count)
                .sum();
    }


    /**
     * The DLT listener never skips a record, so a record it cannot store stalls its partition. Each of these did: a
     * tombstone (no value); U+0000 in a value and a key, and through the JSON escape in an event id and the error that
     * quotes it (PostgreSQL text refuses it with SQL state 22021); and an event id of 7,200 characters, too long for
     * the btree index on event_id. Each gets a row and is counted, and the partition moves on.
     */
    @Test
    void tombstoneNulAndOverlongEventId_shouldBeStoredWithoutStallingTheDeadLetterPartition() throws Exception {
        String key = "poison-" + System.nanoTime();
        String longEventId = Stream.generate(() -> UUID.randomUUID().toString())
                .limit(200)
                .collect(Collectors.joining());
        double storedBefore = deadLettersStored();

        // One partition, so each consumer group dead-letters them to one DLT partition in this order.
        sendToPartitionZero(key, null);
        sendToPartitionZero(key + "\u0000", "\u0000not json " + key);
        sendToPartitionZero(key, cancellationWithoutData(key + "\\u0000nul"));
        sendToPartitionZero(key, cancellationWithoutData(longEventId));
        sendToPartitionZero(key, cancellationWithoutData(key + "-next"));

        // Four consumer groups read the order topic, and each dead-letters every record. The copies of a raw record
        // after the first are duplicates, while every copy of an envelope with a usable event id counts (the first
        // stores its row, the others update it): 1 + 1 + 4 + 1 + 4. A group's copy of the last record is behind its
        // copies of the others.
        await(Duration.ofSeconds(60), () -> deadLettersStored() >= storedBefore + 11 && jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dead_letter_events WHERE event_id = ?", Integer.class, key + "-next") == 1);
        Assertions.assertNull(jdbcTemplate.queryForObject(
                "SELECT event_id FROM dead_letter_events WHERE message_key = ? AND payload = ''", String.class, key));
        Assertions.assertEquals("\uFFFDnot json " + key, jdbcTemplate.queryForObject(
                "SELECT payload FROM dead_letter_events WHERE message_key = ?", String.class, key + "\uFFFD"));
        String error = jdbcTemplate.queryForObject(
                "SELECT error_message FROM dead_letter_events WHERE event_id = ?", String.class, key + "\uFFFDnul");
        Assertions.assertTrue(error.contains("event " + key + "\uFFFDnul ("), error);
        Assertions.assertNull(jdbcTemplate.queryForObject(
                "SELECT event_id FROM dead_letter_events WHERE payload = ?", String.class,
                cancellationWithoutData(longEventId)));
        Assertions.assertEquals(5, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dead_letter_events WHERE message_key IN (?, ?)",
                Integer.class, key, key + "\uFFFD"));

        // This payload has no event id and its content hash was already consumed. Only the replay
        // header surviving the broker and the recoverer can associate the new failure with its row.
        Long rawId = jdbcTemplate.queryForObject(
                "SELECT id FROM dead_letter_events WHERE message_key = ?", Long.class, key + "\uFFFD");
        String cookie = extractSessionCookie(login());
        EntityExchangeResult<Map> replay = restTestClient.post()
                .uri(url("/dead-letters/" + rawId + "/replay"))
                .headers(headers -> headers.addAll(headersWithCookie(cookie)))
                .exchange()
                .returnResult(Map.class);
        Assertions.assertEquals(HttpStatus.OK, replay.getStatus());
        await(Duration.ofSeconds(60), () -> jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM dead_letter_events
                WHERE id = ? AND replay_attempts = 1 AND replay_status = 'REPLAY_FAILED'
                  AND last_replay_error IS NOT NULL
                """, Integer.class, rawId) == 1);
        Assertions.assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dead_letter_events WHERE message_key = ?", Integer.class, key + "\uFFFD"));
    }


    private void sendToPartitionZero(String key, String value) throws Exception {
        kafkaTemplate.send("order-events", 0, key, value).get(30, TimeUnit.SECONDS);
    }


    /** An order.cancelled event without its data, which every consumer group dead-letters on its first attempt. */
    private static String cancellationWithoutData(String eventId) {
        return """
                {"event_id":"%s","event_version":1,"event_type":"order.cancelled","aggregate_type":"ORDER",
                 "aggregate_id":424243,"occurred_at":"2026-04-25T12:00:00","data":{}}
                """.formatted(eventId);
    }


    private double deadLettersStored() {
        return meterRegistry.find("onlineorder.dead_letter.stored")
                .tags("source_topic", "order-events")
                .counters()
                .stream()
                .mapToDouble(Counter::count)
                .sum();
    }


    /**
     * POST /dead-letters/{id}/replay exists only with Kafka on: the replay outcome is audited with the admin who is
     * signed in to the request, not with an actor a test hands to the service.
     */
    @Test
    void deadLetterReplay_shouldAuditTheOutcomeWithTheSignedInAdmin() throws Exception {
        String topic = "audit-replay-it";
        try (AdminClient admin = AdminClient.create(Map.of(
                AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
        }
        LocalDateTime now = LocalDateTime.now();
        String eventId = "audit-replay-" + System.nanoTime();
        jdbcTemplate.update("""
                INSERT INTO dead_letter_events (source_topic, dead_letter_topic, message_key, payload, error_message,
                                                replay_status, replay_attempts, event_id, created_at, updated_at)
                VALUES (?, ?, 'audit-key', '{"replayed": true}', 'listener failed', 'PENDING', 0, ?, ?, ?)
                """, topic, topic + ".dlt", eventId, now, now);
        long deadLetterId = jdbcTemplate.queryForObject(
                "SELECT id FROM dead_letter_events WHERE event_id = ?", Long.class, eventId);
        String sessionCookie = extractSessionCookie(login());

        EntityExchangeResult<Map> replay = restTestClient.post()
                .uri(url("/dead-letters/" + deadLetterId + "/replay"))
                .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(sessionCookie)))
                .exchange()
                .returnResult(Map.class);

        Assertions.assertEquals(HttpStatus.OK, replay.getStatus());
        Assertions.assertEquals("REPLAYED", replay.getResponseBody().get("replay_status"));
        List<Map<String, Object>> entries = jdbcTemplate.queryForList("""
                SELECT actor_customer_id, actor_role, action, details
                FROM audit_log
                WHERE target_type = 'DEAD_LETTER_EVENT' AND target_id = ?
                """, String.valueOf(deadLetterId));
        Assertions.assertEquals(1, entries.size());
        Map<String, Object> entry = entries.get(0);
        Assertions.assertEquals(
                jdbcTemplate.queryForObject("SELECT id FROM customers WHERE email = 'demo@example.com'", Long.class),
                ((Number) entry.get("actor_customer_id")).longValue()
        );
        Assertions.assertEquals("ROLE_ADMIN", entry.get("actor_role"));
        Assertions.assertEquals("dead_letter.replay", entry.get("action"));
        JsonNode details = objectMapper.readTree((String) entry.get("details"));
        Assertions.assertEquals("REPLAYED", details.get("outcome").asString());
        Assertions.assertEquals(1, details.get("attempt").asInt());
        Assertions.assertEquals(topic, details.get("source_topic").asString());
    }


    private EntityExchangeResult<String> login() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", "demo@example.com");
        form.add("password", "demo123");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        return restTestClient.post()
                .uri(url("/login"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body(form)
                .exchange()
                .returnResult(String.class);
    }


    private HttpHeaders jsonHeaders(String sessionCookie) {
        HttpHeaders headers = headersWithCookie(sessionCookie);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }


    private HttpHeaders headersWithCookie(String sessionCookie) {
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, sessionCookie);
        return headers;
    }


    private String extractSessionCookie(EntityExchangeResult<String> response) {
        String rawCookie = response.getResponseHeaders().getFirst(HttpHeaders.SET_COOKIE);
        if (rawCookie == null) {
            return null;
        }
        int separator = rawCookie.indexOf(';');
        return separator >= 0 ? rawCookie.substring(0, separator) : rawCookie;
    }


    private String url(String path) {
        return "http://localhost:" + port + path;
    }


    private void await(Duration timeout, Condition condition) {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            if (condition.matches()) {
                return;
            }
            try {
                Thread.sleep(500);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for condition", ex);
            }
        }
        Assertions.fail("Condition was not satisfied within " + timeout);
    }


    @FunctionalInterface
    private interface Condition {
        boolean matches();
    }
}
