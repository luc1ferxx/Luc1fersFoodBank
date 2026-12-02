package io.github.luc1ferxx.foodbank;


import jakarta.servlet.Filter;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.client.RestTestClient;


import java.util.concurrent.atomic.AtomicReference;


/**
 * The thread an anonymous request on the application port runs on, through the real servlet container: a virtual one
 * by default, one of Tomcat's own pool with app.web.virtual-threads.enabled=false.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.autoconfigure.exclude=org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                        "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration",
                "spring.cache.type=none"
        }
)
@ActiveProfiles("h2")
@AutoConfigureRestTestClient
class VirtualThreadsConfigTests {

    private static final AtomicReference<Thread> REQUEST_THREAD = new AtomicReference<>();

    @LocalServerPort
    private int port;

    @Autowired
    private RestTestClient restTestClient;


    @Test
    void request_shouldRunOnAVirtualThread() {
        Thread thread = requestThread(restTestClient, port);

        Assertions.assertTrue(thread.isVirtual(), thread::toString);
        Assertions.assertTrue(thread.getName().startsWith("tomcat-handler-"), thread::getName);
    }


    @Nested
    @TestPropertySource(properties = "app.web.virtual-threads.enabled=false")
    class SwitchedOff {

        @LocalServerPort
        private int port;

        @Autowired
        private RestTestClient restTestClient;


        @Test
        void request_shouldRunOnTomcatsPlatformThreads() {
            Thread thread = requestThread(restTestClient, port);

            Assertions.assertFalse(thread.isVirtual(), thread::toString);
            Assertions.assertTrue(thread.getName().startsWith("http-nio-"), thread::getName);
        }
    }


    private static Thread requestThread(RestTestClient client, int port) {
        REQUEST_THREAD.set(null);
        Assertions.assertEquals(
                HttpStatus.OK,
                client.get()
                        .uri("http://localhost:" + port + "/restaurants/menu")
                        .exchange()
                        .returnResult(String.class)
                        .getStatus()
        );
        Thread thread = REQUEST_THREAD.get();
        Assertions.assertNotNull(thread, "the filter saw no request");
        return thread;
    }


    @TestConfiguration
    static class RequestThreadRecorder {

        @Bean
        Filter requestThreadRecorder() {
            return (request, response, chain) -> {
                REQUEST_THREAD.set(Thread.currentThread());
                chain.doFilter(request, response);
            };
        }
    }
}
