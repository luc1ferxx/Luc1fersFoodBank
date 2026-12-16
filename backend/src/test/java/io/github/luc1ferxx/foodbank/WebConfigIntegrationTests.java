package io.github.luc1ferxx.foodbank;


import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;


import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;


/**
 * What a public request costs ({@link WebConfig}, server.compression, spring.mvc.publish-request-handled-events),
 * through the real server, which does the compressing: the hashed static files are kept for a year, the demo pictures
 * for a day, the page and a missing file not at all, and each type server.compression lists is gzipped; and a
 * signed-in browser's public reads never look its session up in Redis, while its signed-in requests still do. The
 * files under src/test/resources/public stand in for the embedded frontend build, which the tests run without.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("h2")
@Testcontainers(disabledWithoutDocker = true)
class WebConfigIntegrationTests {

    private static final String HASHED_FILE = "/static/web-config-test-Q2x7Lp0A.js";
    private static final String HASHED_STYLES = "/static/web-config-test-Q2x7Lp0A.css";
    private static final String DEMO_PICTURE = "/static/demo/web-config-test.svg";
    private static final String MISSING_FILE = "/static/web-config-test-missing-Q2x7Lp0A.js";
    private static final String PASSWORD = "demo123";
    /**
     * What looking a session up and saving it sends Redis (Spring Session's RedisSessionRepository).
     */
    private static final List<String> SESSION_COMMANDS = List.of("hgetall", "exists", "hmset", "hset", "pexpireat");

    @Container
    static GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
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
    private StringRedisTemplate redis;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();


    @Test
    void hashedStaticFiles_areKeptForAYearAndGzipped_whileThePageAndAMissingFileAreNotKept() throws Exception {
        byte[] file = fixture(HASHED_FILE);

        HttpResponse<byte[]> gzipped = get(HASHED_FILE, "Accept-Encoding", "gzip");
        Assertions.assertEquals(200, gzipped.statusCode());
        Assertions.assertEquals("max-age=31536000, public, immutable", header(gzipped, "Cache-Control"));
        Assertions.assertEquals("gzip", header(gzipped, "Content-Encoding"));
        Assertions.assertEquals("accept-encoding", header(gzipped, "Vary"), "a shared cache keeps both forms apart");
        Assertions.assertArrayEquals(file, gunzip(gzipped.body()));

        HttpResponse<byte[]> identity = get(HASHED_FILE);
        Assertions.assertEquals(200, identity.statusCode());
        Assertions.assertNull(header(identity, "Content-Encoding"));
        Assertions.assertEquals("accept-encoding", header(identity, "Vary"));
        Assertions.assertArrayEquals(file, identity.body());

        HttpResponse<byte[]> styles = get(HASHED_STYLES, "Accept-Encoding", "gzip");
        Assertions.assertEquals("max-age=31536000, public, immutable", header(styles, "Cache-Control"));
        Assertions.assertEquals("gzip", header(styles, "Content-Encoding"));
        Assertions.assertArrayEquals(fixture(HASHED_STYLES), gunzip(styles.body()));

        HttpResponse<byte[]> picture = get(DEMO_PICTURE, "Accept-Encoding", "gzip");
        Assertions.assertEquals(200, picture.statusCode());
        Assertions.assertEquals("max-age=86400, public", header(picture, "Cache-Control"));
        Assertions.assertNull(header(picture, "Last-Modified"), "nothing to check a stale picture against");
        Assertions.assertEquals("gzip", header(picture, "Content-Encoding"));
        Assertions.assertArrayEquals(fixture(DEMO_PICTURE), gunzip(picture.body()));

        // The page names the hashed files of its release, so a browser must load it again every time.
        for (String page : List.of("/", "/index.html")) {
            HttpResponse<byte[]> response = get(page, "Accept", "text/html");
            Assertions.assertEquals(200, response.statusCode(), page);
            Assertions.assertTrue(String.valueOf(header(response, "Cache-Control")).contains("no-store"), page);
        }
        HttpResponse<byte[]> missing = get(MISSING_FILE);
        Assertions.assertEquals(404, missing.statusCode());
        Assertions.assertTrue(String.valueOf(header(missing, "Cache-Control")).contains("no-store"), MISSING_FILE);
    }


    @Test
    void aSignedInBrowsersPublicReads_neverLookItsSessionUp() throws Exception {
        String session = signUpAndLogIn();
        Long restaurantId = jdbcTemplate.queryForObject("SELECT MIN(id) FROM restaurants", Long.class);
        Assertions.assertNotNull(restaurantId, "the h2 profile seeds the demo restaurants");
        Map<String, Long> before = sessionCommands();

        for (String path : List.of("/", HASHED_FILE, DEMO_PICTURE, "/restaurants", "/restaurants/menu",
                "/restaurant/" + restaurantId + "/menu")) {
            Assertions.assertEquals(200, get(path, "Cookie", session).statusCode(), path);
        }
        Assertions.assertEquals(404, get(MISSING_FILE, "Cookie", session).statusCode());
        // The request event looked the session up after the answer had gone out: give such a lookup time to show.
        Thread.sleep(300);
        Assertions.assertEquals(before, sessionCommands(), "public reads send Redis no session command");

        Assertions.assertEquals(200, get("/me", "Cookie", session).statusCode());
        Assertions.assertNotEquals(before, sessionCommands(), "a signed-in request still reads its session");
    }


    /**
     * Through POST /signup and the form login, as a browser does; the session cookie the login answers with.
     */
    private String signUpAndLogIn() throws Exception {
        String email = "web-config-" + System.nanoTime() + "@example.com";
        HttpResponse<byte[]> signUp = send(HttpRequest.newBuilder(url("/signup"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"email": "%s", "password": "%s", "first_name": "Web", "last_name": "Config"}
                        """.formatted(email, PASSWORD))));
        Assertions.assertEquals(201, signUp.statusCode());
        HttpResponse<byte[]> login = send(HttpRequest.newBuilder(url("/login"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(
                        "username=" + URLEncoder.encode(email, StandardCharsets.UTF_8) + "&password=" + PASSWORD)));
        Assertions.assertEquals(200, login.statusCode());
        return login.headers().allValues("Set-Cookie").stream()
                .map(cookie -> cookie.split(";", 2)[0])
                .filter(cookie -> cookie.startsWith("SESSION="))
                .findFirst()
                .orElseThrow(() -> new AssertionError("the login answers with its session cookie"));
    }


    /**
     * How often Redis has run each session command so far, by its own count.
     */
    private Map<String, Long> sessionCommands() {
        Properties stats = redis.execute(
                (RedisCallback<Properties>) connection -> connection.serverCommands().info("commandstats"));
        Assertions.assertNotNull(stats);
        Map<String, Long> calls = new TreeMap<>();
        for (String command : SESSION_COMMANDS) {
            String value = stats.getProperty("cmdstat_" + command, "calls=0,");
            calls.put(command, Long.parseLong(value.substring("calls=".length(), value.indexOf(','))));
        }
        return calls;
    }


    private HttpResponse<byte[]> get(String path, String... headers) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(url(path)).GET();
        if (headers.length > 0) {
            request.headers(headers);
        }
        return send(request);
    }


    private HttpResponse<byte[]> send(HttpRequest.Builder request) throws IOException, InterruptedException {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
    }


    private URI url(String path) {
        return URI.create("http://localhost:" + port + path);
    }


    private static String header(HttpResponse<?> response, String name) {
        return response.headers().firstValue(name).orElse(null);
    }


    /**
     * A file under src/test/resources/public, of more than the 2 KB below which Tomcat compresses nothing.
     */
    private static byte[] fixture(String path) throws IOException {
        byte[] content = new ClassPathResource("public" + path).getContentAsByteArray();
        Assertions.assertTrue(content.length > 2048, path + " is above Tomcat's compression minimum");
        return content;
    }


    private static byte[] gunzip(byte[] body) throws IOException {
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
            return in.readAllBytes();
        }
    }
}
