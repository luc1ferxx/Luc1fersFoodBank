package io.github.luc1ferxx.foodbank.observability;


import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.client.EntityExchangeResult;
import org.springframework.test.web.servlet.client.RestTestClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;


import java.util.List;


/**
 * An exception that no handler answers leaves the DispatcherServlet, and Tomcat logs it after Spring's observation
 * filter has closed the request's scope, so that line carries no trace id. This runs the real container, which is the
 * only place that line is written: the id in the response's X-Trace-Id header must find the stack trace in the log.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=" +
                        "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                        "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration",
                "app.security.rate-limit.enabled=false"
        }
)
// Without it Spring Boot tests switch W3C propagation off and the logs carry no trace id at all.
@AutoConfigureTracing
@AutoConfigureRestTestClient
@ActiveProfiles("h2")
@Import(UnhandledExceptionTraceIntegrationTests.FailingProbe.class)
@ExtendWith(OutputCaptureExtension.class)
class UnhandledExceptionTraceIntegrationTests {

    private static final String FAILURE = "unhandled failure of the trace probe";

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;


    @Test
    void unhandledException_shouldBeLoggedWithTheTraceIdOfItsResponse(CapturedOutput output) {
        EntityExchangeResult<String> response = restTestClient.get()
                .uri("http://localhost:" + port + "/restaurants/trace-probe")
                .exchange()
                .returnResult(String.class);

        Assertions.assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatus());
        String traceId = response.getResponseHeaders().getFirst("X-Trace-Id");
        Assertions.assertNotNull(traceId);
        List<String> failureLines = output.getOut().lines().filter(line -> line.contains(FAILURE)).toList();
        Assertions.assertFalse(failureLines.isEmpty(), "the failure is logged");
        Assertions.assertTrue(
                failureLines.stream().anyMatch(line -> line.contains("ERROR") && line.contains(traceId)),
                () -> "no ERROR line with the stack trace carries trace id " + traceId + ": " + failureLines
        );
    }


    @RestController
    static class FailingProbe {

        // Under /restaurants/**, which anonymous GETs may reach, so the request gets as far as the controller.
        @GetMapping("/restaurants/trace-probe")
        String fail() {
            throw new IllegalStateException(FAILURE);
        }
    }
}
