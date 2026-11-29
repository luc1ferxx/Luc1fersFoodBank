package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.messaging.OutboxEventPublisher;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;


import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;


/**
 * One trace from the checkout request to the Kafka consumer, across the outbox table: the HTTP request's trace
 * context is stored with the outbox row, the publisher's relay span continues it, the KafkaTemplate send span is
 * its child and puts the traceparent on the record, and the listener's consumer span continues that. Also checks
 * that a request's Redis commands are exported as its child spans.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.tracing.sampling.probability=1.0",
                "management.opentelemetry.tracing.export.schedule-delay=100ms"
        }
)
// Spring Boot tests set management.tracing.export.enabled=false unless asked for, which also switches W3C propagation
// off. OTLP export stays off (management.tracing.export.otlp.enabled follows TRACING_EXPORT_ENABLED, false by
// default); spans go to the in-memory exporter below.
@AutoConfigureTracing
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureRestTestClient
// Closed after the class, so its Kafka consumers cannot join the groups of a later class's broker on a reused port.
@DirtiesContext
class OutboxKafkaTraceContinuityTests {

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

    private static final String ORDER_TOPIC = "order-events";

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private InMemorySpanExporter spanExporter;


    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration,classpath:db/demo");
        registry.add("app.kafka.enabled", () -> "true");
        registry.add("app.kafka.order-topic", () -> ORDER_TOPIC);
        registry.add("app.outbox.publisher-enabled", () -> "true");
        registry.add("app.outbox.publish-interval", () -> "200ms");
        registry.add("app.cleanup.enabled", () -> "false");
        registry.add("app.security.rate-limit.enabled", () -> "false");
        registry.add("spring.kafka.consumer.group-id", () -> "onlineorder-trace-it");
    }


    @TestConfiguration
    static class SpanCapture {

        @Bean
        InMemorySpanExporter inMemorySpanExporter() {
            return InMemorySpanExporter.create();
        }
    }


    @Test
    void checkoutTrace_shouldContinueThroughOutboxPublisherAndKafkaConsumer() {
        String sessionCookie = login();
        HttpHeaders cartHeaders = jsonHeaders(sessionCookie);
        EntityExchangeResult<String> cartResponse = restTestClient.post()
                .uri(url("/cart"))
                .headers(requestHeaders -> requestHeaders.addAll(cartHeaders))
                .body(Map.of("menu_id", 1))
                .exchange()
                .returnResult(String.class);
        Assertions.assertTrue(cartResponse.getStatus().is2xxSuccessful(), cartResponse::toString);

        String traceId = HexFormat.of().formatHex(randomBytes(16));
        HttpHeaders checkoutHeaders = jsonHeaders(sessionCookie);
        checkoutHeaders.set("Idempotency-Key", "trace-it-" + traceId);
        checkoutHeaders.set("traceparent", "00-" + traceId + "-" + HexFormat.of().formatHex(randomBytes(8)) + "-01");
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
        // W3C traceparent in, the same OpenTelemetry trace id out.
        Assertions.assertEquals(traceId, checkoutResponse.getResponseHeaders().getFirst("X-Trace-Id"));
        long orderId = ((Number) checkoutResponse.getResponseBody().get("id")).longValue();

        List<String> storedTraceParents = jdbcTemplate.queryForList(
                "SELECT trace_parent FROM outbox_events WHERE aggregate_type = 'ORDER' AND aggregate_id = ?",
                String.class,
                orderId
        );
        Assertions.assertFalse(storedTraceParents.isEmpty());
        storedTraceParents.forEach(traceParent ->
                Assertions.assertTrue(
                        traceParent != null && traceParent.startsWith("00-" + traceId + "-"),
                        () -> "outbox row should carry the request trace, got " + traceParent
                ));

        // Spring Kafka 4 names the listener span "<topic> process" (OpenTelemetry messaging conventions; 3.x: "receive").
        SpanData consumerSpan = awaitSpan(Duration.ofSeconds(30), traceId, SpanKind.CONSUMER, ORDER_TOPIC + " process");
        SpanData producerSpan = findSpan(traceId, SpanKind.PRODUCER, ORDER_TOPIC + " send")
                .orElseThrow(() -> new AssertionError("No Kafka send span in trace " + traceId + ": " + spans(traceId)));
        SpanData relaySpan = findSpan(traceId, SpanKind.CONSUMER, ORDER_TOPIC + " outbox relay")
                .orElseThrow(() -> new AssertionError("No outbox relay span in trace " + traceId + ": " + spans(traceId)));

        // The consumed record belongs to the originating request's trace.
        Assertions.assertEquals(traceId, consumerSpan.getTraceId());
        Assertions.assertEquals(producerSpan.getSpanId(), consumerSpan.getParentSpanId());
        Assertions.assertEquals(relaySpan.getSpanId(), producerSpan.getParentSpanId());
        Assertions.assertTrue(
                spans(traceId).stream().anyMatch(span -> span.getSpanId().equals(relaySpan.getParentSpanId())),
                () -> "The relay span's parent should be a span of the checkout request: " + spans(traceId)
        );

        // The publisher's scheduled runs (every 200ms here) are observed but their empty spans are not exported.
        String publisherClass = OutboxEventPublisher.class.getName();
        Assertions.assertTrue(
                spanExporter.getFinishedSpanItems().stream().noneMatch(span ->
                        publisherClass.equals(span.getAttributes().get(AttributeKey.stringKey("code.namespace")))),
                "scheduled outbox poller spans should not be exported"
        );
    }


    /**
     * Spring Boot 4 observes every Lettuce command, so the Redis work of a sampled request (here the session read
     * and write) is exported as client spans of the request's trace; Spring Boot 3.5 only timed the commands.
     * docs/operations.md describes the extra span volume and how to switch them off.
     */
    @Test
    void authenticatedRequest_shouldExportItsRedisCommandsAsChildSpans() {
        String sessionCookie = login();
        String traceId = HexFormat.of().formatHex(randomBytes(16));
        HttpHeaders headers = jsonHeaders(sessionCookie);
        headers.set("traceparent", "00-" + traceId + "-" + HexFormat.of().formatHex(randomBytes(8)) + "-01");

        EntityExchangeResult<String> cartResponse = restTestClient.get()
                .uri(url("/cart"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.OK, cartResponse.getStatus());

        SpanData serverSpan = awaitSpan(Duration.ofSeconds(10), traceId, SpanKind.SERVER, "http get /cart");
        SpanData sessionRead = awaitSpan(Duration.ofSeconds(10), traceId, SpanKind.CLIENT, "hgetall");
        List<SpanData> redisSpans = spans(traceId).stream()
                .filter(span -> "redis".equals(span.getAttributes().get(AttributeKey.stringKey("db.system"))))
                .toList();

        Assertions.assertTrue(redisSpans.contains(sessionRead), () -> "hgetall should be a Redis span: " + spans(traceId));
        redisSpans.forEach(redisSpan -> {
            Assertions.assertEquals(SpanKind.CLIENT, redisSpan.getKind(), redisSpan::toString);
            Assertions.assertTrue(
                    descendsFrom(redisSpan, serverSpan, spans(traceId)),
                    () -> "Redis span " + redisSpan.getName() + " should belong to the request: " + spans(traceId)
            );
        });
    }


    private static boolean descendsFrom(SpanData span, SpanData ancestor, List<SpanData> trace) {
        Map<String, SpanData> byId = new HashMap<>();
        trace.forEach(candidate -> byId.put(candidate.getSpanId(), candidate));
        SpanData current = span;
        while (current != null) {
            if (current.getParentSpanId().equals(ancestor.getSpanId())) {
                return true;
            }
            current = byId.get(current.getParentSpanId());
        }
        return false;
    }


    private SpanData awaitSpan(Duration timeout, String traceId, SpanKind kind, String name) {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            Optional<SpanData> span = findSpan(traceId, kind, name);
            if (span.isPresent()) {
                return span.get();
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for span " + name, ex);
            }
        }
        throw new AssertionError("No " + kind + " span '" + name + "' in trace " + traceId + " within " + timeout
                + "; spans in trace: " + spans(traceId));
    }


    private Optional<SpanData> findSpan(String traceId, SpanKind kind, String name) {
        return spans(traceId).stream()
                .filter(span -> span.getKind() == kind && span.getName().equals(name))
                .findFirst();
    }


    private List<SpanData> spans(String traceId) {
        return spanExporter.getFinishedSpanItems().stream()
                .filter(span -> span.getTraceId().equals(traceId))
                .toList();
    }


    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        do {
            ThreadLocalRandom.current().nextBytes(bytes);
        } while (isAllZero(bytes));
        return bytes;
    }


    private static boolean isAllZero(byte[] bytes) {
        for (byte value : bytes) {
            if (value != 0) {
                return false;
            }
        }
        return true;
    }


    private String login() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", "demo@example.com");
        form.add("password", "demo123");

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        EntityExchangeResult<String> response = restTestClient.post()
                .uri(url("/login"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body(form)
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.OK, response.getStatus());
        String rawCookie = response.getResponseHeaders().getFirst(HttpHeaders.SET_COOKIE);
        Assertions.assertNotNull(rawCookie);
        return rawCookie.split(";", 2)[0];
    }


    private HttpHeaders jsonHeaders(String sessionCookie) {
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, sessionCookie);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }


    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
