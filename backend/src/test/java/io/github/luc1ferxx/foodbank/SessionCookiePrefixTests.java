package io.github.luc1ferxx.foodbank;


import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;


import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;


/**
 * The session cookie as the Kubernetes ConfigMap names it, through the form login and the Spring Session filter over a
 * Redis session store, on a real server: in a MockMvc context Spring Boot takes the cookie settings from the servlet
 * context (a WAR deployment), not from server.servlet.session.cookie. A browser keeps a {@code __Host-} cookie only when
 * it is Secure, has the Path / and no Domain, so no other host of the site can set one; the server reads the session
 * from that name only.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"SESSION_COOKIE_NAME=__Host-SESSION", "SESSION_COOKIE_SECURE=true"}
)
@ActiveProfiles("h2")
@Testcontainers(disabledWithoutDocker = true)
class SessionCookiePrefixTests {

    private static final String COOKIE = "__Host-SESSION";
    private static final String PASSWORD = "demo123";

    @Container
    static GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("spring.cache.type", () -> "redis");
    }

    @LocalServerPort
    private int port;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();


    @Test
    void theSignIn_shouldAnswerAHostPrefixedCookieThatAloneCarriesTheSession() throws Exception {
        String email = "session-cookie-" + System.nanoTime() + "@example.com";
        Assertions.assertEquals(201, send(HttpRequest.newBuilder(url("/signup"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"email": "%s", "password": "%s", "first_name": "Session", "last_name": "Cookie"}
                        """.formatted(email, PASSWORD)))).statusCode());
        HttpResponse<String> login = send(HttpRequest.newBuilder(url("/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "username=" + URLEncoder.encode(email, StandardCharsets.UTF_8) + "&password=" + PASSWORD)));
        Assertions.assertEquals(200, login.statusCode());

        String setCookie = setCookie(login, COOKIE);
        List<String> parts = List.of(setCookie.split("; "));
        Assertions.assertEquals(Set.of("Path=/", "Secure", "HttpOnly", "SameSite=Lax"),
                Set.copyOf(parts.subList(1, parts.size())), setCookie);
        String value = parts.getFirst().substring(COOKIE.length() + 1);

        HttpResponse<String> me = me(COOKIE + "=" + value);
        Assertions.assertEquals(200, me.statusCode());
        Assertions.assertTrue(me.body().contains("\"email\":\"" + email + "\""), me.body());
        // The plain name, which a sibling host could set for this one, carries no session.
        Assertions.assertEquals(401, me("SESSION=" + value).statusCode());

        // Spring Session expires the cookie it named, and logout also clears a SESSION cookie from before the rename.
        HttpResponse<String> logout = send(HttpRequest.newBuilder(url("/logout"))
                .header("Cookie", COOKIE + "=" + value)
                .POST(HttpRequest.BodyPublishers.noBody()));
        Assertions.assertEquals(200, logout.statusCode());
        String expired = setCookie(logout, COOKIE);
        Assertions.assertTrue(expired.startsWith(COOKIE + "=;") && expired.contains("; Max-Age=0;"), expired);
        // Tomcat writes Spring Security's deleteCookies with an Expires date in the past only.
        String expiredOldName = setCookie(logout, "SESSION");
        Assertions.assertTrue(expiredOldName.startsWith("SESSION=; Expires=Thu, 01 Jan 1970"), expiredOldName);
        Assertions.assertEquals(401, me(COOKIE + "=" + value).statusCode());
    }


    private HttpResponse<String> me(String cookie) throws Exception {
        return send(HttpRequest.newBuilder(url("/me")).header("Cookie", cookie).GET());
    }


    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }


    private URI url(String path) {
        return URI.create("http://localhost:" + port + path);
    }


    private static String setCookie(HttpResponse<?> response, String name) {
        List<String> cookies = response.headers().allValues("Set-Cookie");
        return cookies.stream()
                .filter(cookie -> cookie.startsWith(name + "="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no " + name + " cookie: " + cookies));
    }
}
