package io.github.luc1ferxx.foodbank;


import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.Session;
import org.springframework.session.config.annotation.web.http.EnableSpringHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;


import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;


/**
 * Runs the real servlet container and Spring Session filter over an in-memory session store instead of
 * Redis, so a session created by an anonymous request, including one created during the /error dispatch,
 * shows up as a stored session and a SESSION cookie. MockMvc never writes a session cookie, so this class
 * is where the no-Set-Cookie checks can actually fail.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("h2")
@AutoConfigureRestTestClient
class AnonymousSessionStoreTests {

    private static final Map<String, Session> SESSIONS = new ConcurrentHashMap<>();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.cache.type", () -> "none");
        registry.add("app.kafka.enabled", () -> "false");
        registry.add("app.outbox.publisher-enabled", () -> "false");
        registry.add("app.cleanup.enabled", () -> "false");
        registry.add("app.security.rate-limit.enabled", () -> "false");
    }

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private ObjectMapper objectMapper;


    @BeforeEach
    void clearSessions() {
        SESSIONS.clear();
    }


    /**
     * A request for /error itself is a REQUEST dispatch: only the error dispatch of another request may show the page.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/cart", "/orders", "/me", "/notifications", "/actuator/metrics", "/unknown-spa-route", "/error"})
    void anonymousGet_toProtectedPath_shouldNotStoreSessionOrIssueSessionCookie(String path) {
        EntityExchangeResult<String> response = restTestClient.get()
                .uri(url(path))
                .headers(requestHeaders -> requestHeaders.addAll(browserHeaders()))
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.UNAUTHORIZED, response.getStatus());
        assertNoSessionCreated(response);
    }


    @Test
    void anonymousPost_toProtectedEndpoint_shouldNotStoreSessionOrIssueSessionCookie() {
        HttpHeaders headers = browserHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        EntityExchangeResult<String> response = restTestClient.post()
                .uri(url("/cart"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body("{\"menu_id\":1}")
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.UNAUTHORIZED, response.getStatus());
        assertNoSessionCreated(response);
    }


    @Test
    void anonymousGet_toPublicEndpoint_shouldNotStoreSessionOrIssueSessionCookie() {
        EntityExchangeResult<String> response = restTestClient.get()
                .uri(url("/restaurants/menu"))
                .headers(requestHeaders -> requestHeaders.addAll(browserHeaders()))
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.OK, response.getStatus());
        assertNoSessionCreated(response);
    }


    @Test
    void anonymousLogout_shouldNotStoreSessionOrIssueSessionCookie() {
        EntityExchangeResult<String> response = restTestClient.post()
                .uri(url("/logout"))
                .headers(requestHeaders -> requestHeaders.addAll(browserHeaders()))
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.OK, response.getStatus());
        assertNoSessionCreated(response);
    }


    /**
     * Spring MVC answers an unsupported Content-Type with sendError(415), and the container forwards it to Spring
     * Boot's error page, which an anonymous caller may reach: 415 in Boot's body, which names no message and no
     * stack trace, instead of the entry point's 401. MockMvc performs no error dispatch, so only this class sees it.
     */
    @Test
    void anonymousRequest_thatEndsInErrorDispatch_shouldNotStoreSessionOrIssueSessionCookie() {
        HttpHeaders headers = browserHeaders();
        headers.setContentType(MediaType.TEXT_PLAIN);

        EntityExchangeResult<String> response = restTestClient.post()
                .uri(url("/signup"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body("not json")
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, response.getStatus());
        JsonNode body = objectMapper.readTree(response.getResponseBody());
        Assertions.assertEquals(List.of("timestamp", "status", "error", "path"), List.copyOf(body.propertyNames()));
        Assertions.assertEquals(415, body.get("status").asInt());
        Assertions.assertEquals("/signup", body.get("path").asString());
        assertNoSessionCreated(response);
    }


    /**
     * No converter reads YAML either: Spring's own YAML converter, which WebConfig removes, read it without the
     * application's Jackson settings (camelCase names, a fraction cut to a whole number, no 1 MiB limit).
     */
    @Test
    void anonymousPost_inYaml_shouldGet415() {
        HttpHeaders headers = browserHeaders();
        headers.setContentType(MediaType.APPLICATION_YAML);

        EntityExchangeResult<String> response = restTestClient.post()
                .uri(url("/signup"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body("email: yaml-" + System.nanoTime() + "@example.com\npassword: demo123\n")
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, response.getStatus());
        assertNoSessionCreated(response);
    }


    /**
     * No converter writes XML or YAML: Spring MVC's sendError(406) reaches the error page too, and Spring Boot's error
     * controller answers the status without a body, since it cannot write either.
     */
    @ParameterizedTest
    @CsvSource({"/restaurants/menu, application/xml", "/restaurants, application/yaml"})
    void anonymousGet_thatAcceptsNoMediaTypeTheApiWrites_shouldGet406(String path, String accept) {
        EntityExchangeResult<String> response = restTestClient.get()
                .uri(url(path))
                .accept(MediaType.parseMediaType(accept))
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.NOT_ACCEPTABLE, response.getStatus());
        Assertions.assertNull(response.getResponseBody());
        assertNoSessionCreated(response);
    }


    /**
     * A client that prefers text/html gets the 406 as Spring Boot's Whitelabel page, which ends with the status line: a
     * message or a stack trace would come after it.
     */
    @Test
    void anonymousGet_thatAcceptsOnlyHtml_shouldGetTheWhitelabelPageWithoutMessage() {
        EntityExchangeResult<String> response = restTestClient.get()
                .uri(url("/restaurants/menu"))
                .accept(MediaType.TEXT_HTML)
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.NOT_ACCEPTABLE, response.getStatus());
        Assertions.assertTrue(MediaType.TEXT_HTML.equalsTypeAndSubtype(response.getResponseHeaders().getContentType()));
        String body = response.getResponseBody();
        Assertions.assertTrue(body.startsWith("<html><body><h1>Whitelabel Error Page</h1>"), body);
        String statusLine = "<div>There was an unexpected error (type=Not Acceptable, status=406).</div>";
        Assertions.assertTrue(body.endsWith(statusLine + "</body></html>"), body);
        assertNoSessionCreated(response);
    }


    @Test
    void failedLogin_shouldNotStoreSessionOrIssueSessionCookie() {
        EntityExchangeResult<String> response = login("missing-" + System.nanoTime() + "@example.com", "wrong-password");

        Assertions.assertEquals(HttpStatus.UNAUTHORIZED, response.getStatus());
        assertNoSessionCreated(response);
    }


    @Test
    void successfulLogin_shouldStoreOneSessionThatAuthorizesTheNextRequest() {
        EntityExchangeResult<String> loginResponse = login("demo@example.com", "demo123");

        Assertions.assertEquals(HttpStatus.OK, loginResponse.getStatus());
        Assertions.assertEquals(1, SESSIONS.size());
        String sessionCookie = extractSessionCookie(loginResponse);
        Assertions.assertNotNull(sessionCookie);

        HttpHeaders headers = browserHeaders();
        headers.add(HttpHeaders.COOKIE, sessionCookie);
        EntityExchangeResult<String> cartResponse = restTestClient.get()
                .uri(url("/cart"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.OK, cartResponse.getStatus());
        Assertions.assertEquals(1, SESSIONS.size());
    }


    private EntityExchangeResult<String> login(String email, String password) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", email);
        form.add("password", password);

        HttpHeaders headers = browserHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);
        return restTestClient.post()
                .uri(url("/login"))
                .headers(requestHeaders -> requestHeaders.addAll(headers))
                .body(form)
                .exchange()
                .returnResult(String.class);
    }


    /**
     * Sends the Accept header a browser fetch() sends by default; an Accept of application/json alone
     * would hide the saved-request session because the request cache skips JSON-only requests.
     */
    private HttpHeaders browserHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.ALL));
        return headers;
    }


    /**
     * A cookie-clearing Set-Cookie with an empty value, as logout sends, is not a session cookie.
     */
    private void assertNoSessionCreated(EntityExchangeResult<String> response) {
        Assertions.assertTrue(SESSIONS.isEmpty(), "Unexpected stored sessions: " + SESSIONS.keySet());
        Assertions.assertNull(extractSessionCookie(response));
    }


    private String extractSessionCookie(EntityExchangeResult<String> response) {
        List<String> setCookies = response.getResponseHeaders().getOrEmpty(HttpHeaders.SET_COOKIE);
        return setCookies.stream()
                .map(setCookie -> setCookie.split(";", 2)[0])
                .filter(cookie -> cookie.matches("^(SESSION|JSESSIONID)=.+"))
                .findFirst()
                .orElse(null);
    }


    private String url(String path) {
        return "http://localhost:" + port + path;
    }


    @TestConfiguration
    @EnableSpringHttpSession
    static class InMemorySessionStoreConfig {

        @Bean
        MapSessionRepository sessionRepository() {
            return new MapSessionRepository(SESSIONS);
        }
    }
}
