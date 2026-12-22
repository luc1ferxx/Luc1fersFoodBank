package io.github.luc1ferxx.foodbank.observability;


import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.luc1ferxx.foodbank.error.ApiErrorResponseFactory;
import io.github.luc1ferxx.foodbank.error.ApiErrorResponseWriter;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.coyote.BadRequestException;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.session.MapSession;
import org.springframework.session.MapSessionRepository;
import org.springframework.session.web.http.SessionRepositoryFilter;
import org.springframework.web.servlet.HandlerMapping;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;


import java.io.IOException;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;


class RequestTraceFilterTests {

    @Test
    void doFilter_whenNoSpanIsInScope_shouldEchoTraceHeaderIntoResponseAndMdc() throws Exception {
        RequestTraceFilter filter = filter(Tracer.NOOP);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/orders");
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<String> traceIdInsideFilterChain = new AtomicReference<>();
        request.addHeader(RequestTraceFilter.TRACE_ID_HEADER, "trace-12345");

        filter.doFilter(request, response, (servletRequest, servletResponse) ->
                traceIdInsideFilterChain.set(MDC.get("traceId"))
        );

        Assertions.assertEquals("trace-12345", response.getHeader(RequestTraceFilter.TRACE_ID_HEADER));
        Assertions.assertEquals("trace-12345", traceIdInsideFilterChain.get());
        Assertions.assertEquals("trace-12345", request.getAttribute(RequestTraceFilter.TRACE_ID_ATTRIBUTE));
        Assertions.assertNull(MDC.get("traceId"));
    }


    @Test
    void doFilter_whenSpanIsInScope_shouldReturnItsTraceIdInsteadOfClientHeader() throws Exception {
        String otelTraceId = "4bf92f3577b34da6a3ce929d0e0e4736";
        Tracer tracer = Mockito.mock(Tracer.class);
        Span span = Mockito.mock(Span.class);
        TraceContext context = Mockito.mock(TraceContext.class);
        Mockito.when(tracer.currentSpan()).thenReturn(span);
        Mockito.when(span.context()).thenReturn(context);
        Mockito.when(context.traceId()).thenReturn(otelTraceId);

        RequestTraceFilter filter = filter(tracer);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/orders");
        MockHttpServletResponse response = new MockHttpServletResponse();
        request.addHeader(RequestTraceFilter.TRACE_ID_HEADER, "client-trace-12345");

        filter.doFilter(request, response, (servletRequest, servletResponse) -> {
        });

        Assertions.assertEquals(otelTraceId, response.getHeader(RequestTraceFilter.TRACE_ID_HEADER));
        Assertions.assertEquals(otelTraceId, request.getAttribute(RequestTraceFilter.TRACE_ID_ATTRIBUTE));
    }


    @Test
    void doFilter_whenTheChainThrows_shouldLogItWithTheTraceIdAndRethrowTheSameException() {
        RequestTraceFilter filter = filter(Tracer.NOOP);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/orders/42");
        request.addHeader(RequestTraceFilter.TRACE_ID_HEADER, "trace-12345");
        // The dispatcher sets the matched route template before a handler runs; the log names it, not the raw URI.
        request.setAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE, "/orders/{orderId}");
        IllegalStateException failure = new IllegalStateException("handler bug");

        List<ILoggingEvent> events = capturingFilterLog(() -> Assertions.assertSame(
                failure,
                Assertions.assertThrows(IllegalStateException.class, () -> filter.doFilter(
                        request,
                        new MockHttpServletResponse(),
                        (servletRequest, servletResponse) -> {
                            throw failure;
                        }
                ))
        ));

        Assertions.assertEquals(1, events.size(), "exactly one log event, got " + events);
        ILoggingEvent event = events.get(0);
        Assertions.assertEquals(Level.ERROR, event.getLevel());
        Assertions.assertEquals("Unhandled exception in GET /orders/{orderId}", event.getFormattedMessage());
        Assertions.assertEquals("trace-12345", event.getMDCPropertyMap().get("traceId"));
        Assertions.assertEquals(IllegalStateException.class.getName(), event.getThrowableProxy().getClassName());
        Assertions.assertNull(MDC.get("traceId"));
    }


    @Test
    void doFilter_whenTheClientWentAway_shouldRethrowWithoutLoggingAnError() {
        RequestTraceFilter filter = filter(Tracer.NOOP);
        IOException brokenPipe = new IOException("Broken pipe");

        List<ILoggingEvent> events = capturingFilterLog(() -> Assertions.assertSame(
                brokenPipe,
                Assertions.assertThrows(IOException.class, () -> filter.doFilter(
                        new MockHttpServletRequest("GET", "/orders"),
                        new MockHttpServletResponse(),
                        (servletRequest, servletResponse) -> {
                            throw brokenPipe;
                        }
                ))
        ));

        Assertions.assertEquals(List.of(), events);
    }


    @Test
    void doFilter_whenTomcatRejectsTheRequest_shouldRethrowWithoutLoggingAnError() throws Exception {
        RequestTraceFilter filter = filter(Tracer.NOOP);
        // A chunked body Tomcat cannot read (directly, and as a servlet's root cause) and a form it cannot decode:
        // Tomcat answers them 400 and logs them at DEBUG only.
        List<Exception> rejections = List.of(
                new BadRequestException("Invalid chunk header"),
                new ServletException("Request processing failed", new BadRequestException("Invalid chunk header")),
                new InvalidParameterException("Character decoding failed", 400)
        );

        for (Exception rejection : rejections) {
            FilterChain chain = Mockito.mock(FilterChain.class);
            Mockito.doThrow(rejection).when(chain).doFilter(Mockito.any(), Mockito.any());

            List<ILoggingEvent> events = capturingFilterLog(() -> Assertions.assertSame(
                    rejection,
                    Assertions.assertThrows(Exception.class, () -> filter.doFilter(
                            new MockHttpServletRequest("POST", "/login"),
                            new MockHttpServletResponse(),
                            chain
                    ))
            ));

            Assertions.assertEquals(List.of(), events, rejection.toString());
        }
    }


    /**
     * Redis down, hanging or answering with an error: the session filter lets each of these through as it is.
     */
    @Test
    void doFilter_whenRedisCannotServeTheSession_shouldAnswer503AndLogOneLine() throws Exception {
        List<DataAccessException> outages = List.of(
                new RedisConnectionFailureException("Redis connection failed", new IOException("Connection refused")),
                new QueryTimeoutException("Redis command timed out", new IOException("Timed out after 500 ms")),
                new RedisSystemException("Error in execution", new IOException("OOM command not allowed"))
        );

        for (DataAccessException outage : outages) {
            MockHttpServletRequest request = new MockHttpServletRequest("GET", "/orders");
            request.addHeader(RequestTraceFilter.TRACE_ID_HEADER, "trace-12345");
            MockHttpServletResponse response = new MockHttpServletResponse();

            List<ILoggingEvent> events = capturingFilterLog(() -> Assertions.assertDoesNotThrow(
                    () -> filter(Tracer.NOOP).doFilter(request, response, (servletRequest, servletResponse) -> {
                        throw outage;
                    })
            ));

            Assertions.assertEquals(503, response.getStatus());
            Assertions.assertEquals("1", response.getHeader(HttpHeaders.RETRY_AFTER));
            Assertions.assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
            JsonNode body = JsonMapper.shared().readTree(response.getContentAsString());
            Assertions.assertEquals("SERVICE_UNAVAILABLE", body.path("code").asString());
            Assertions.assertEquals("trace-12345", body.path("trace_id").asString());
            Assertions.assertEquals("/orders", body.path("path").asString());

            Assertions.assertEquals(1, events.size(), "exactly one log event, got " + events);
            ILoggingEvent event = events.get(0);
            Assertions.assertEquals(Level.WARN, event.getLevel());
            Assertions.assertEquals("Session store unavailable, answered 503: GET ?: " + outage.getCause(),
                    event.getFormattedMessage());
            Assertions.assertNull(event.getThrowableProxy(), "no stack trace");
            Assertions.assertEquals("trace-12345", event.getMDCPropertyMap().get("traceId"));
        }
    }


    /**
     * Through Spring Session's own filter, which saves the session once the handler has written its answer.
     */
    @Test
    void doFilter_whenTheSessionCannotBeSaved_shouldReplaceTheHandlersAnswer() throws Exception {
        Filter sessionFilter = new SessionRepositoryFilter<>(new MapSessionRepository(new HashMap<>()) {
            @Override
            public void save(MapSession session) {
                throw new QueryTimeoutException("Redis command timed out");
            }
        });
        MockHttpServletResponse response = new MockHttpServletResponse();

        FilterChain handler = (request, wrappedResponse) -> {
            ((HttpServletRequest) request).getSession();
            HttpServletResponse answer = (HttpServletResponse) wrappedResponse;
            answer.setHeader("X-Frame-Options", "SAMEORIGIN");
            answer.setHeader(HttpHeaders.CACHE_CONTROL, "max-age=30, public");
            answer.setHeader(HttpHeaders.ETAG, "\"orders\"");
            answer.setHeader(HttpHeaders.CONTENT_LENGTH, "1000");
            answer.setHeader(HttpHeaders.SET_COOKIE, "SESSION=; Max-Age=0");
            answer.getOutputStream().print("{\"orders\":[]}");
        };

        filter(Tracer.NOOP).doFilter(
                new MockHttpServletRequest("GET", "/orders"),
                response,
                (request, wrappedResponse) -> sessionFilter.doFilter(request, wrappedResponse, handler)
        );

        Assertions.assertEquals(503, response.getStatus());
        String body = response.getContentAsString();
        Assertions.assertTrue(body.startsWith("{\"code\":\"SERVICE_UNAVAILABLE\""), body);
        Assertions.assertEquals("no-store", response.getHeader(HttpHeaders.CACHE_CONTROL));
        Assertions.assertNull(response.getHeader(HttpHeaders.ETAG));
        // The mock keeps the header's text and drops only the length it stands for.
        Assertions.assertEquals(0, response.getContentLength());
        Assertions.assertNull(response.getHeader(HttpHeaders.SET_COOKIE));
        Assertions.assertEquals("SAMEORIGIN", response.getHeader("X-Frame-Options"), "a security header stays");
    }


    @Test
    void doFilter_whenTheSessionStoreDidNotFail_shouldStillLogAnErrorAndRethrow() throws Exception {
        // The DispatcherServlet wraps a handler's exception; a statement of the login runs in a filter.
        for (Exception bug : List.of(
                new ServletException("Request processing failed", new QueryTimeoutException("statement timeout")),
                new BadSqlGrammarException("login", "UPDATE custmers", new SQLException("no such table"))
        )) {
            assertLoggedAsAnErrorAndRethrown(
                    bug, new MockHttpServletRequest("GET", "/orders"), new MockHttpServletResponse());
        }
    }


    @Test
    void doFilter_whenRedisFailsAfterTheAnswerLeft_shouldStillLogAnErrorAndRethrow() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        response.setCommitted(true);

        assertLoggedAsAnErrorAndRethrown(
                new QueryTimeoutException("Redis command timed out"),
                new MockHttpServletRequest("GET", "/orders"),
                response
        );
    }


    /**
     * The push stream has started its async request when its first write saves the session.
     */
    @Test
    void doFilter_whenTheSessionOfAStreamCannotBeSaved_shouldAlsoEndTheAsyncRequest() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/events/stream");
        request.setAsyncSupported(true);
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter(Tracer.NOOP).doFilter(request, response, (servletRequest, servletResponse) -> {
            servletRequest.startAsync();
            throw new QueryTimeoutException("Redis command timed out");
        });

        Assertions.assertEquals(503, response.getStatus());
        Assertions.assertFalse(request.isAsyncStarted(), "nothing else would end it before its timeout");
    }


    private static void assertLoggedAsAnErrorAndRethrown(
            Exception failure,
            MockHttpServletRequest request,
            MockHttpServletResponse response
    ) throws Exception {
        FilterChain chain = Mockito.mock(FilterChain.class);
        Mockito.doThrow(failure).when(chain).doFilter(Mockito.any(), Mockito.any());

        List<ILoggingEvent> events = capturingFilterLog(() -> Assertions.assertSame(
                failure,
                Assertions.assertThrows(Exception.class, () -> filter(Tracer.NOOP).doFilter(request, response, chain))
        ));

        Assertions.assertEquals(List.of(Level.ERROR), events.stream().map(ILoggingEvent::getLevel).toList());
        Assertions.assertNotNull(events.get(0).getThrowableProxy(), "with the stack trace");
        Assertions.assertEquals(200, response.getStatus(), "the container answers it");
    }


    /** The filter's log events of the action, each with the MDC as it was when the event was logged. */
    private static List<ILoggingEvent> capturingFilterLog(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(RequestTraceFilter.class);
        ListAppender<ILoggingEvent> captured = new ListAppender<>() {
            @Override
            protected void append(ILoggingEvent event) {
                // An event copies the MDC only when first asked; the filter clears it before the test could ask.
                event.prepareForDeferredProcessing();
                super.append(event);
            }
        };
        captured.start();
        logger.addAppender(captured);
        try {
            action.run();
        } finally {
            logger.detachAppender(captured);
            captured.stop();
        }
        return captured.list;
    }


    private static RequestTraceFilter filter(Tracer tracer) {
        return new RequestTraceFilter(
                new StaticListableBeanFactory(Map.of("tracer", tracer)).getBeanProvider(Tracer.class),
                new ApiErrorResponseWriter(new ApiErrorResponseFactory(), JsonMapper.builder().build())
        );
    }
}
