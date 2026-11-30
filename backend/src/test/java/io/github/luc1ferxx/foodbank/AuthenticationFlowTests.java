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
import org.springframework.security.provisioning.UserDetailsManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.ExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("h2")
@Testcontainers(disabledWithoutDocker = true)
@AutoConfigureRestTestClient
class AuthenticationFlowTests {

    @Container
    static GenericContainer<?> REDIS = new GenericContainer<>("redis:7.4-alpine")
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("app.security.rate-limit.enabled", () -> "false");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private UserDetailsManager userDetailsManager;

    @Test
    void signup_shouldPersistUserLifecycleDefaults() {
        String email = "signup-" + System.nanoTime() + "@example.com";

        ExchangeResult response = restTestClient.post()
                .uri(url("/signup"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "email", email,
                        "password", "demo123",
                        "first_name", "Ada",
                        "last_name", "Lovelace"
                ))
                .exchange()
                .returnResult();

        Assertions.assertEquals(HttpStatus.CREATED, response.getStatus());
        Map<String, Object> row = jdbcTemplate.queryForMap(
                """
                        SELECT account_status, failed_login_attempts, locked_until, last_login_at
                        FROM customers
                        WHERE email = ?
                        """,
                email
        );
        Assertions.assertEquals("ACTIVE", row.get("account_status"));
        Assertions.assertEquals(0, ((Number) row.get("failed_login_attempts")).intValue());
        Assertions.assertNull(row.get("locked_until"));
        Assertions.assertNull(row.get("last_login_at"));
    }

    @Test
    void mixedCaseLoginLookup_shouldRetainUserAuthorities() {
        String email = "case-" + System.nanoTime() + "@example.com";

        ExchangeResult signupResponse = restTestClient.post()
                .uri(url("/signup"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "email", email,
                        "password", "demo123",
                        "first_name", "Case",
                        "last_name", "User"
                ))
                .exchange()
                .returnResult();
        Assertions.assertEquals(HttpStatus.CREATED, signupResponse.getStatus());

        var userDetails = userDetailsManager.loadUserByUsername(email.toUpperCase());

        Assertions.assertTrue(userDetails.getAuthorities().stream()
                .anyMatch(authority -> "ROLE_USER".equals(authority.getAuthority())));
    }

    @Test
    void h2DemoCheckout_shouldAddCartItemAndReturnPaidOrder() {
        EntityExchangeResult<String> loginResponse = login("demo@example.com", "demo123");
        Assertions.assertEquals(HttpStatus.OK, loginResponse.getStatus());
        String sessionCookie = extractSessionCookie(loginResponse);
        Assertions.assertNotNull(sessionCookie);

        HttpHeaders cartHeaders = jsonHeadersWithCookie(sessionCookie);
        ExchangeResult addToCartResponse = restTestClient.post()
                .uri(url("/cart"))
                .headers(requestHeaders -> requestHeaders.addAll(cartHeaders))
                .body(Map.of("menu_id", 1))
                .exchange()
                .returnResult();
        Assertions.assertEquals(HttpStatus.OK, addToCartResponse.getStatus());

        EntityExchangeResult<Map> cartResponse = restTestClient.get()
                .uri(url("/cart"))
                .headers(requestHeaders -> requestHeaders.addAll(headersWithCookie(sessionCookie)))
                .exchange()
                .returnResult(Map.class);
        Assertions.assertEquals(HttpStatus.OK, cartResponse.getStatus());
        Assertions.assertEquals(4.89, ((Number) cartResponse.getResponseBody().get("total_price")).doubleValue(), 0.01);

        HttpHeaders checkoutHeaders = jsonHeadersWithCookie(sessionCookie);
        checkoutHeaders.set("Idempotency-Key", "h2-demo-checkout-" + System.nanoTime());
        EntityExchangeResult<Map> checkoutResponse = restTestClient.post()
                .uri(url("/payments/checkout"))
                .headers(requestHeaders -> requestHeaders.addAll(checkoutHeaders))
                .body(Map.of(
                        "cardholder_name", "Demo User",
                        "card_number", "4242424242424242",
                        "expiry", "12/30",
                        "cvv", "123"
                ))
                .exchange()
                .returnResult(Map.class);

        Assertions.assertEquals(HttpStatus.OK, checkoutResponse.getStatus());
        Assertions.assertEquals("PAID", checkoutResponse.getResponseBody().get("status"));
        Assertions.assertEquals(4.89, ((Number) checkoutResponse.getResponseBody().get("total_price")).doubleValue(), 0.01);
    }

    @Test
    void repeatedFailedLogins_shouldLockAccount_untilLockExpires_thenSuccessfulLoginShouldResetState() {
        String email = "login-" + System.nanoTime() + "@example.com";
        String password = "demo123";

        ExchangeResult signupResponse = restTestClient.post()
                .uri(url("/signup"))
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of(
                        "email", email,
                        "password", password,
                        "first_name", "Grace",
                        "last_name", "Hopper"
                ))
                .exchange()
                .returnResult();
        Assertions.assertEquals(HttpStatus.CREATED, signupResponse.getStatus());

        for (int attempt = 0; attempt < 5; attempt++) {
            EntityExchangeResult<String> loginResponse = login(email, "wrong-password");
            Assertions.assertEquals(HttpStatus.UNAUTHORIZED, loginResponse.getStatus());
        }

        Map<String, Object> lockedRow = jdbcTemplate.queryForMap(
                "SELECT failed_login_attempts, locked_until FROM customers WHERE email = ?",
                email
        );
        Assertions.assertEquals(5, ((Number) lockedRow.get("failed_login_attempts")).intValue());
        Timestamp lockedUntil = (Timestamp) lockedRow.get("locked_until");
        Assertions.assertNotNull(lockedUntil);

        // A right and a wrong password alike: 401, and the failed attempt neither extends nor resets the lock.
        for (String lockedPassword : List.of(password, "wrong-password")) {
            EntityExchangeResult<String> lockedLoginResponse = login(email, lockedPassword);
            Assertions.assertEquals(HttpStatus.UNAUTHORIZED, lockedLoginResponse.getStatus());

            Map<String, Object> stillLockedRow = jdbcTemplate.queryForMap(
                    "SELECT failed_login_attempts, locked_until FROM customers WHERE email = ?",
                    email
            );
            Assertions.assertEquals(5, ((Number) stillLockedRow.get("failed_login_attempts")).intValue());
            Assertions.assertEquals(lockedUntil, stillLockedRow.get("locked_until"));
        }

        jdbcTemplate.update(
                "UPDATE customers SET locked_until = ? WHERE email = ?",
                Timestamp.valueOf(LocalDateTime.now().minusMinutes(1)),
                email
        );

        EntityExchangeResult<String> successfulLoginResponse = login(email, password);
        Assertions.assertEquals(HttpStatus.OK, successfulLoginResponse.getStatus());

        Map<String, Object> resetRow = jdbcTemplate.queryForMap(
                "SELECT failed_login_attempts, locked_until, last_login_at FROM customers WHERE email = ?",
                email
        );
        Assertions.assertEquals(0, ((Number) resetRow.get("failed_login_attempts")).intValue());
        Assertions.assertNull(resetRow.get("locked_until"));
        Assertions.assertNotNull(resetRow.get("last_login_at"));
    }

    private EntityExchangeResult<String> login(String email, String password) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", email);
        form.add("password", password);

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        return restTestClient.post()
                .uri(url("/login"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body(form)
                .exchange()
                .returnResult(String.class);
    }

    private HttpHeaders jsonHeadersWithCookie(String sessionCookie) {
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
        return rawCookie.split(";", 2)[0];
    }

    private String url(String path) {
        return "http://localhost:" + port + path;
    }
}
