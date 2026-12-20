package io.github.luc1ferxx.foodbank.observability;


import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import org.apache.coyote.BadRequestException;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.servlet.HandlerMapping;


import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;


class RequestTraceFilterTests {

    @Test
    void doFilter_whenNoSpanIsInScope_shouldEchoTraceHeaderIntoResponseAndMdc() throws Exception {
        RequestTraceFilter filter = new RequestTraceFilter(tracerProvider(Tracer.NOOP));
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

        RequestTraceFilter filter = new RequestTraceFilter(tracerProvider(tracer));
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
        RequestTraceFilter filter = new RequestTraceFilter(tracerProvider(Tracer.NOOP));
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
        RequestTraceFilter filter = new RequestTraceFilter(tracerProvider(Tracer.NOOP));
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
        RequestTraceFilter filter = new RequestTraceFilter(tracerProvider(Tracer.NOOP));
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


    private static ObjectProvider<Tracer> tracerProvider(Tracer tracer) {
        return new StaticListableBeanFactory(Map.of("tracer", tracer)).getBeanProvider(Tracer.class);
    }
}
