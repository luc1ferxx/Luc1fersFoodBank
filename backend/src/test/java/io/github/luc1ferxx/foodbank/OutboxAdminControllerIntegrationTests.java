package io.github.luc1ferxx.foodbank;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.ExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.time.LocalDateTime;
import java.util.Map;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "app.security.rate-limit.enabled=false",
                "spring.autoconfigure.exclude=org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                        "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration",
                "spring.cache.type=none"
        }
)
@ActiveProfiles("h2")
@AutoConfigureRestTestClient
class OutboxAdminControllerIntegrationTests {

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcTemplate jdbcTemplate;


    @Test
    void failedOutboxEndpoint_shouldRequireAdminRole() {
        EntityExchangeResult<String> anonymousResponse = restTestClient.get()
                .uri(url("/admin/outbox/events/failed"))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.UNAUTHORIZED, anonymousResponse.getStatus());

        String userCookie = signupAndLoginUser();
        EntityExchangeResult<String> userResponse = restTestClient.get()
                .uri(url("/admin/outbox/events/failed"))
                .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(userCookie)))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.FORBIDDEN, userResponse.getStatus());

        String adminCookie = login("demo@example.com", "demo123");
        EntityExchangeResult<String> adminResponse = restTestClient.get()
                .uri(url("/admin/outbox/events/failed"))
                .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(adminCookie)))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.OK, adminResponse.getStatus());
    }


    @Test
    void adminPathWithoutARuleOfItsOwn_shouldStillRequireAdminRole() {
        // No AppConfig matcher names it and no handler serves it: only the /admin/** rule guards it.
        String path = "/admin/outbox/events";
        Assertions.assertEquals(
                HttpStatus.UNAUTHORIZED,
                restTestClient.get().uri(url(path)).exchange().returnResult(String.class).getStatus()
        );

        String userCookie = signupAndLoginUser();
        EntityExchangeResult<String> userResponse = restTestClient.get()
                .uri(url(path))
                .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(userCookie)))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.FORBIDDEN, userResponse.getStatus());

        String adminCookie = login("demo@example.com", "demo123");
        EntityExchangeResult<String> adminResponse = restTestClient.get()
                .uri(url(path))
                .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(adminCookie)))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, adminResponse.getStatus());
    }


    @Test
    void retryFailedEvent_shouldOnlyRetryFailedEventsAndClearRetryState() {
        String adminCookie = login("demo@example.com", "demo123");
        Long failedEventId = insertOutboxEvent("FAILED", 10, "Kafka unavailable", LocalDateTime.now());

        EntityExchangeResult<Map> retryResponse = restTestClient.post()
                .uri(url("/admin/outbox/events/" + failedEventId + "/retry"))
                .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(adminCookie)))
                .exchange()
                .returnResult(Map.class);

        Assertions.assertEquals(HttpStatus.OK, retryResponse.getStatus());
        Assertions.assertEquals("PENDING", retryResponse.getResponseBody().get("status"));
        Assertions.assertEquals(0, ((Number) retryResponse.getResponseBody().get("attempts")).intValue());
        Assertions.assertNull(retryResponse.getResponseBody().get("last_error"));
        Assertions.assertNull(retryResponse.getResponseBody().get("published_at"));

        Map<String, Object> retriedRow = jdbcTemplate.queryForMap(
                "SELECT status, attempts, last_error, published_at FROM outbox_events WHERE id = ?",
                failedEventId
        );
        Assertions.assertEquals("PENDING", retriedRow.get("status"));
        Assertions.assertEquals(0, ((Number) retriedRow.get("attempts")).intValue());
        Assertions.assertNull(retriedRow.get("last_error"));
        Assertions.assertNull(retriedRow.get("published_at"));

        Long processingEventId = insertOutboxEvent("PROCESSING", 2, null, null);
        EntityExchangeResult<String> processingRetryResponse = restTestClient.post()
                .uri(url("/admin/outbox/events/" + processingEventId + "/retry"))
                .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(adminCookie)))
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.BAD_REQUEST, processingRetryResponse.getStatus());
        Map<String, Object> processingRow = jdbcTemplate.queryForMap(
                "SELECT status, attempts FROM outbox_events WHERE id = ?",
                processingEventId
        );
        Assertions.assertEquals("PROCESSING", processingRow.get("status"));
        Assertions.assertEquals(2, ((Number) processingRow.get("attempts")).intValue());
    }


    @Test
    void abandonFailedEvent_shouldRequireAdminAReasonAndAFailedEventAndBeAudited() {
        Long failedEventId = insertOutboxEvent("FAILED", 10, "RecordTooLargeException", null);
        HttpHeaders userHeaders = jsonHeadersWithCookie(signupAndLoginUser());
        EntityExchangeResult<String> userResponse = restTestClient.post()
                .uri(url("/admin/outbox/events/" + failedEventId + "/abandon"))
                .headers(requestHeaders -> requestHeaders.addAll(userHeaders))
                .body(Map.of("reason", "too large"))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.FORBIDDEN, userResponse.getStatus());

        HttpHeaders adminHeaders = jsonHeadersWithCookie(login("demo@example.com", "demo123"));
        EntityExchangeResult<String> withoutReason = restTestClient.post()
                .uri(url("/admin/outbox/events/" + failedEventId + "/abandon"))
                .headers(requestHeaders -> requestHeaders.addAll(adminHeaders))
                .body(Map.of("reason", " "))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, withoutReason.getStatus());
        Assertions.assertEquals("FAILED", jdbcTemplate.queryForObject(
                "SELECT status FROM outbox_events WHERE id = ?", String.class, failedEventId));

        EntityExchangeResult<Map> abandonResponse = restTestClient.post()
                .uri(url("/admin/outbox/events/" + failedEventId + "/abandon"))
                .headers(requestHeaders -> requestHeaders.addAll(adminHeaders))
                .body(Map.of("reason", "  Record over the broker limit; order cancelled by hand  "))
                .exchange()
                .returnResult(Map.class);
        Assertions.assertEquals(HttpStatus.OK, abandonResponse.getStatus());
        Assertions.assertEquals("ABANDONED", abandonResponse.getResponseBody().get("status"));
        Assertions.assertEquals("RecordTooLargeException", abandonResponse.getResponseBody().get("last_error"));
        Assertions.assertNull(abandonResponse.getResponseBody().get("published_at"));
        Assertions.assertEquals(
                "outbox_event.abandon|ROLE_ADMIN",
                jdbcTemplate.queryForObject("""
                        SELECT action || '|' || actor_role FROM audit_log
                        WHERE target_type = 'OUTBOX_EVENT' AND target_id = ?
                        """, String.class, String.valueOf(failedEventId))
        );
        Assertions.assertTrue(jdbcTemplate.queryForObject("""
                SELECT details FROM audit_log WHERE target_type = 'OUTBOX_EVENT' AND target_id = ?
                """, String.class, String.valueOf(failedEventId))
                .contains("\"reason\":\"Record over the broker limit; order cancelled by hand\""));

        EntityExchangeResult<String> again = restTestClient.post()
                .uri(url("/admin/outbox/events/" + failedEventId + "/abandon"))
                .headers(requestHeaders -> requestHeaders.addAll(adminHeaders))
                .body(Map.of("reason", "twice"))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.BAD_REQUEST, again.getStatus());
        EntityExchangeResult<String> missing = restTestClient.post()
                .uri(url("/admin/outbox/events/999999999/abandon"))
                .headers(requestHeaders -> requestHeaders.addAll(adminHeaders))
                .body(Map.of("reason", "gone"))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.NOT_FOUND, missing.getStatus());
        Assertions.assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM audit_log WHERE target_type = 'OUTBOX_EVENT' AND target_id = ?",
                Integer.class, String.valueOf(failedEventId)), "refused attempts are not audited");
    }


    private HttpHeaders jsonHeadersWithCookie(String sessionCookie) {
        HttpHeaders headers = headersWithCookie(sessionCookie);
        headers.setContentType(MediaType.APPLICATION_JSON);
        return headers;
    }


    private Long insertOutboxEvent(String status, int attempts, String lastError, LocalDateTime publishedAt) {
        String uniqueId = "test-outbox-" + status.toLowerCase() + "-" + System.nanoTime();
        LocalDateTime now = LocalDateTime.now();
        jdbcTemplate.update(
                """
                        INSERT INTO outbox_events (
                            aggregate_type, aggregate_id, event_id, topic, event_key, event_type, payload,
                            status, attempts, last_error, created_at, updated_at, published_at
                        )
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                "ORDER",
                100L,
                uniqueId,
                "order-events",
                "100",
                "order.created",
                "{}",
                status,
                attempts,
                lastError,
                now,
                now,
                publishedAt
        );
        return jdbcTemplate.queryForObject(
                "SELECT id FROM outbox_events WHERE event_id = ?",
                Long.class,
                uniqueId
        );
    }


    private String signupAndLoginUser() {
        String email = "outbox-user-" + System.nanoTime() + "@example.com";
        ExchangeResult signupResponse = restTestClient.post()
                .uri(url("/signup"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "email", email,
                        "password", "demo123",
                        "first_name", "Outbox",
                        "last_name", "User"
                ))
                .exchange()
                .returnResult();
        Assertions.assertEquals(HttpStatus.CREATED, signupResponse.getStatus());
        return login(email, "demo123");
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


    private HttpHeaders headersWithCookie(String sessionCookie) {
        HttpHeaders headers = new HttpHeaders();
        headers.add(HttpHeaders.COOKIE, sessionCookie);
        return headers;
    }


    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
