package io.github.luc1ferxx.foodbank;


import org.apache.coyote.AbstractProtocol;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroup;
import org.springframework.boot.health.actuate.endpoint.HealthEndpointGroups;
import org.springframework.boot.micrometer.metrics.test.autoconfigure.AutoConfigureMetrics;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatWebServer;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;


import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ServerSocket;
import java.time.Duration;
import java.util.Map;


/**
 * The deployment layout: MANAGEMENT_SERVER_PORT moves the actuator to its own port, where Prometheus and the
 * Kubernetes probes reach it without a session, while the application port keeps serving the API and no longer
 * exposes /actuator. Redis refuses connections here, as in an outage every pod shares: the readiness probe stays UP
 * with the default readiness group, and /actuator/health reports the outage.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "management.server.port=0",
                "spring.autoconfigure.exclude=org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                        "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration"
        }
)
// Spring Boot tests disable metrics export, and with it the Prometheus endpoint, unless asked for.
@AutoConfigureMetrics
@ActiveProfiles("h2")
@AutoConfigureRestTestClient
class ManagementPortIntegrationTests {

    private static final int UNREACHABLE_REDIS_PORT = unusedPort();


    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", () -> "127.0.0.1");
        registry.add("spring.data.redis.port", () -> UNREACHABLE_REDIS_PORT);
    }


    @LocalServerPort
    private int serverPort;

    @LocalManagementPort
    private int managementPort;

    @Autowired
    private RestTestClient restTestClient;

    @Autowired
    private HealthEndpointGroups healthGroups;

    @Autowired
    private ServletWebServerApplicationContext context;


    @Test
    void managementPort_shouldServePrometheusAndProbesWithoutSession() {
        Assertions.assertNotEquals(serverPort, managementPort);

        EntityExchangeResult<String> scrape = restTestClient.get()
                .uri(management("/actuator/prometheus"))
                .exchange()
                .returnResult(String.class);
        Assertions.assertEquals(HttpStatus.OK, scrape.getStatus());
        Assertions.assertNotNull(scrape.getResponseBody());
        Assertions.assertTrue(scrape.getResponseBody().contains("onlineorder_outbox_oldest_pending_age_seconds"));
        // NaN until the scheduled refresh has read the database; it first runs at startup.
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> restTestClient.get()
                .uri(management("/actuator/prometheus")).exchange().returnResult(String.class).getResponseBody()
                .contains("onlineorder_outbox_backlog{application=\"OnlineOrder\"} 0.0"));
        // The gauge OnlineOrderDeadlinesOverdue reads, also with Kafka off, as here; its first read is 10 s after the
        // start.
        Awaitility.await().atMost(Duration.ofSeconds(30)).until(() -> restTestClient.get()
                .uri(management("/actuator/prometheus")).exchange().returnResult(String.class).getResponseBody()
                .contains("onlineorder_deadlines_oldest_overdue_age_seconds{application=\"OnlineOrder\"} 0.0"));

        assertUp(management("/actuator/health/liveness"));
        assertUp(management("/actuator/health/readiness"));
        Assertions.assertEquals(
                HttpStatus.SERVICE_UNAVAILABLE,
                restTestClient.get().uri(management("/actuator/health")).exchange().returnResult(String.class).getStatus(),
                "Redis is down, which the full health must still report"
        );
    }


    @Test
    void readinessGroup_shouldHoldOnlyTheReadinessState() {
        HealthEndpointGroup readiness = healthGroups.get("readiness");

        Assertions.assertTrue(readiness.isMember("readinessState"));
        Assertions.assertFalse(readiness.isMember("db"));
        Assertions.assertFalse(readiness.isMember("redis"));
    }


    @Test
    void applicationPort_shouldKeepServingApiButNotActuator() {
        Assertions.assertEquals(
                HttpStatus.OK,
                restTestClient.get().uri(server("/restaurants/menu")).exchange().returnResult(String.class).getStatus()
        );

        // Not mapped on this port any more; anonymous requests fall under "authenticated".
        Assertions.assertEquals(
                HttpStatus.UNAUTHORIZED,
                restTestClient.get().uri(server("/actuator/prometheus")).exchange().returnResult(String.class).getStatus()
        );
        EntityExchangeResult<String> health = restTestClient.get()
                .uri(server("/actuator/health"))
                .exchange()
                .returnResult(String.class);
        Assertions.assertNotEquals(HttpStatus.OK, health.getStatus());
    }


    @Test
    void applicationPort_shouldKeepIdleConnectionsOpenLongerThanTheIngress() {
        TomcatWebServer webServer = (TomcatWebServer) context.getWebServer();
        AbstractProtocol<?> protocol = (AbstractProtocol<?>) webServer.getTomcat().getConnector().getProtocolHandler();

        // Above ingress-nginx's upstream-keepalive-timeout (60 s), so nginx closes an idle connection before Tomcat does.
        Assertions.assertEquals(75_000, protocol.getKeepAliveTimeout());
        // A new connection still has to send its request within 10 s.
        Assertions.assertEquals(10_000, protocol.getConnectionTimeout());
    }


    @SuppressWarnings("rawtypes")
    private void assertUp(String url) {
        EntityExchangeResult<Map> response = restTestClient.get().uri(url).exchange().returnResult(Map.class);
        Assertions.assertEquals(HttpStatus.OK, response.getStatus(), url);
        Assertions.assertNotNull(response.getResponseBody());
        Assertions.assertEquals("UP", response.getResponseBody().get("status"), url);
    }


    private String management(String path) {
        return "http://localhost:" + managementPort + path;
    }


    private String server(String path) {
        return "http://localhost:" + serverPort + path;
    }


    private static int unusedPort() {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        } catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }
}
