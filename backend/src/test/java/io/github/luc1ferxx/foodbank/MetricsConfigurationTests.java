package io.github.luc1ferxx.foodbank;


import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;


import java.util.regex.Pattern;


@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.security.rate-limit.enabled=false",
                "spring.autoconfigure.exclude=org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                        "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration",
                "spring.cache.type=none"
        }
)
// Spring Boot tests disable metrics export, and with it the Prometheus endpoint, unless asked for.
@AutoConfigureMetrics
@ActiveProfiles("h2")
@AutoConfigureRestTestClient
class MetricsConfigurationTests {

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private MeterRegistry meterRegistry;


    @Test
    void prometheusEndpoint_shouldExposePoolThreadAndLatencyHistogramMetrics() {
        String adminCookie = login("demo@example.com", "demo123");
        Assertions.assertEquals(
                HttpStatus.OK,
                restTestClient.get().uri(url("/restaurants/menu")).exchange().returnResult(String.class).getStatus()
        );

        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, adminCookie);
        EntityExchangeResult<String> response = restTestClient.get()
                .uri(url("/actuator/prometheus"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.OK, response.getStatus());
        String scrape = response.getResponseBody();
        Assertions.assertNotNull(scrape);

        assertSample(scrape, "hikaricp_connections_max\\{[^}]*pool=\"onlineorder-db\"[^}]*} 30\\.0");
        assertSample(scrape, "hikaricp_connections_acquire_seconds_bucket\\{[^}]*pool=\"onlineorder-db\"");
        // Needs server.tomcat.mbeanregistry.enabled; without it only tomcat_sessions_* is published.
        // -1: on virtual threads (app.web.virtual-threads.enabled) Tomcat has no thread pool of its own to report.
        assertSample(scrape, "tomcat_threads_config_max_threads\\{[^}]*} -1\\.0");
        assertSample(scrape, "tomcat_threads_busy_threads\\{");
        assertSample(scrape, "jvm_threads_virtual_pinned_seconds_count\\{");
        assertSample(scrape, "http_server_requests_seconds_bucket\\{[^}]*le=\"0\\.25\"");
        assertSample(scrape, "http_server_requests_seconds_bucket\\{[^}]*le=\"2\\.0\"");
        // The login above, in Spring Security's authentication observation, tagged with the manager that checked the
        // password: AppConfig observes its ProviderManager, not the wrapper that records the login.
        assertSample(scrape, "spring_security_authentications_seconds_count\\{[^}]*authentication_method=\"ProviderManager\"");
        // The password-hash pool that checked it, with admission off (AppConfig registers them), tagged like the rest.
        assertSample(scrape,
                "onlineorder_password_hash_threads\\{[^}]*application=\"OnlineOrder\"[^}]*} [1-9]\\d*\\.0");
        assertSample(scrape, "onlineorder_password_hash_active\\{[^}]*} \\d+\\.0");
        assertSample(scrape, "onlineorder_password_hash_waiting\\{[^}]*} \\d+\\.0");
        assertSample(scrape, "onlineorder_password_hash_rejected_total\\{[^}]*} 0\\.0");
        // Its per-request observations are off (AppConfig): the login and the menu read above leave no series of
        // the filter chain, the secured request or the authorization.
        Assertions.assertFalse(
                Pattern.compile("spring_security_(filterchains|http_secured_requests|authorizations)")
                        .matcher(scrape).find(),
                "Spring Security's per-request observations should be off"
        );

        // The six SLO boundaries plus +Inf would satisfy the two samples above on their own; the
        // percentiles histogram is what adds the finer buckets that p95/p99 queries need.
        long menuBucketBoundaries = scrape.lines()
                .filter(line -> line.startsWith("http_server_requests_seconds_bucket{"))
                .filter(line -> line.contains("uri=\"/restaurants/menu\""))
                .map(line -> line.replaceAll(".*le=\"([^\"]+)\".*", "$1"))
                .distinct()
                .count();
        Assertions.assertTrue(
                menuBucketBoundaries > 7,
                () -> "Expected percentiles-histogram buckets for http.server.requests, found " + menuBucketBoundaries
        );
    }


    @Test
    void kafkaClientMeters_shouldBeOffExceptTheConsumerLag() {
        // Kafka is off in the h2 profile: these stand in for a consumer's and a producer's meters, named as Spring
        // Boot's Kafka client metrics name them. The lag panel and OnlineOrderKafkaConsumerLag read the first two; the
        // lead, the lag's sibling, stays off, so the prefix let through stays the lag's own.
        Gauge.builder("kafka.consumer.fetch.manager.records.lag.max", () -> 7).tag("client.id", "probe-0")
                .register(meterRegistry);
        Gauge.builder("kafka.consumer.fetch.manager.records.lag", () -> 7)
                .tags("client.id", "probe-0", "topic", "probe", "partition", "0")
                .register(meterRegistry);
        Gauge.builder("kafka.consumer.fetch.manager.records.lead.min", () -> 1).tag("client.id", "probe-0")
                .register(meterRegistry);
        Gauge.builder("kafka.consumer.coordinator.assigned.partitions", () -> 1).tag("client.id", "probe-0")
                .register(meterRegistry);
        Gauge.builder("kafka.producer.record.send.rate", () -> 1).tag("client.id", "probe-producer")
                .register(meterRegistry);

        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, login("demo@example.com", "demo123"));
        String scrape = restTestClient.get()
                .uri(url("/actuator/prometheus"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .exchange()
                .returnResult(String.class)
                .getResponseBody();
        Assertions.assertNotNull(scrape);
        assertSample(scrape, "kafka_consumer_fetch_manager_records_lag_max\\{[^}]*client_id=\"probe-0\"[^}]*} 7\\.0");
        assertSample(scrape, "kafka_consumer_fetch_manager_records_lag\\{[^}]*partition=\"0\"[^}]*} 7\\.0");
        Assertions.assertFalse(scrape.contains("kafka_consumer_fetch_manager_records_lead"), "the lead should be off");
        Assertions.assertFalse(scrape.contains("kafka_consumer_coordinator"), "other consumer meters should be off");
        Assertions.assertFalse(scrape.contains("kafka_producer"), "producer meters should be off");
    }


    @Test
    void requestMetrics_shouldNameConstrainedRoutesWithoutTheirIdConstraint() {
        String adminCookie = login("demo@example.com", "demo123");
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, adminCookie);
        EntityExchangeResult<String> retry = restTestClient.post()
                .uri(url("/admin/refunds/987654321/retry"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, retry.getStatus());

        String scrape = restTestClient.get()
                .uri(url("/actuator/prometheus"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .exchange()
                .returnResult(String.class)
                .getResponseBody();
        Assertions.assertNotNull(scrape);
        assertSample(scrape, "http_server_requests_seconds_count\\{[^}]*uri=\"/admin/refunds/\\{refundId}/retry\"");
        Assertions.assertFalse(scrape.contains("refundId:"), "the uri tag keeps the \\d+ constraint");
    }


    private static void assertSample(String scrape, String regex) {
        Assertions.assertTrue(
                Pattern.compile(regex).matcher(scrape).find(),
                () -> "Prometheus scrape has no sample matching " + regex
        );
    }


    private String login(String email, String password) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", email);
        form.add("password", password);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        EntityExchangeResult<String> response = restTestClient.post()
                .uri(url("/login"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body(form)
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.OK, response.getStatus());
        String sessionCookie = response.getResponseHeaders().getFirst(HttpHeaders.SET_COOKIE);
        Assertions.assertNotNull(sessionCookie);
        return sessionCookie.split(";", 2)[0];
    }


    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
