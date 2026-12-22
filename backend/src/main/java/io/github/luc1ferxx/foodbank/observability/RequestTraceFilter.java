package io.github.luc1ferxx.foodbank.observability;


import io.github.luc1ferxx.foodbank.error.ApiErrorResponseWriter;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.coyote.BadRequestException;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.util.DisconnectedClientHelper;


import java.io.IOException;
import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.UUID;


/**
 * Returns the request's trace id in the {@value #TRACE_ID_HEADER} response header and exposes it to the error
 * responses.
 *
 * <p>Runs right after Spring's ServerHttpObservationFilter (order {@code HIGHEST_PRECEDENCE + 1}), which starts the
 * request's server span from an incoming W3C {@code traceparent} header or as a new trace. The header then carries
 * the OpenTelemetry trace id, the same id the logs (MDC {@code traceId}/{@code spanId}, set by Micrometer Tracing),
 * the exported spans and the Kafka records of this request carry. A client-supplied {@value #TRACE_ID_HEADER} is
 * ignored in that case; clients join a trace by sending {@code traceparent}.
 *
 * <p>When no span is in scope (tracing switched off) the previous behaviour applies: a well-formed incoming
 * {@value #TRACE_ID_HEADER} is echoed, otherwise a random id is generated, and the filter puts it in the MDC itself.
 *
 * <p>An exception that no handler answered (a bug, or a failure in a later filter) is logged here at ERROR with its
 * stack trace and rethrown unchanged, so the container still answers it (a 500). Tomcat logs it again, but only after
 * the observation filter has closed the request's scope, so its line carries no trace id, and the id a user reports
 * from the response would not find the stack trace. A client that went away and a request Tomcat rejects itself (a body
 * or parameters it cannot read, answered 400 or 413) get no line here: neither is a server fault, and Tomcat logs the
 * latter at DEBUG only.
 *
 * <p>When Redis cannot serve the session (it is down, hangs or answers with an error), Spring Session's filter fails
 * every signed-in request, which is an outage, not a bug. This filter then answers itself: the 503, Retry-After and one
 * WARN line without a stack trace that ApiExceptionHandler gives a busy database.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 2)
public class RequestTraceFilter extends OncePerRequestFilter {

    public static final String TRACE_ID_HEADER = "X-Trace-Id";
    public static final String TRACE_ID_ATTRIBUTE = RequestTraceFilter.class.getName() + ".traceId";

    private static final Logger LOGGER = LoggerFactory.getLogger(RequestTraceFilter.class);
    private static final String MDC_TRACE_ID = "traceId";

    private final ObjectProvider<Tracer> tracer;
    private final ApiErrorResponseWriter errorResponseWriter;


    public RequestTraceFilter(ObjectProvider<Tracer> tracer, ApiErrorResponseWriter errorResponseWriter) {
        this.tracer = tracer;
        this.errorResponseWriter = errorResponseWriter;
    }


    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        String traceId = currentTraceId();
        if (traceId != null) {
            response.setHeader(TRACE_ID_HEADER, traceId);
            request.setAttribute(TRACE_ID_ATTRIBUTE, traceId);
            doFilterLoggingFailures(request, response, filterChain);
            return;
        }

        traceId = resolveTraceId(request);
        response.setHeader(TRACE_ID_HEADER, traceId);
        request.setAttribute(TRACE_ID_ATTRIBUTE, traceId);
        MDC.put(MDC_TRACE_ID, traceId);
        try {
            doFilterLoggingFailures(request, response, filterChain);
        } finally {
            MDC.remove(MDC_TRACE_ID);
        }
    }


    private void doFilterLoggingFailures(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        try {
            filterChain.doFilter(request, response);
        } catch (ServletException | IOException | RuntimeException ex) {
            // The route template, never the raw URI (log injection); "?" when no handler was matched.
            Object route = Objects.requireNonNullElse(
                    request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE), "?");
            if (sessionStoreFailed(ex) && !response.isCommitted()) {
                LOGGER.warn(
                        "Session store unavailable, answered 503: {} {}: {}",
                        request.getMethod(),
                        route,
                        NestedExceptionUtils.getMostSpecificCause(ex).toString()
                );
                answerUnavailable(request, response);
                return;
            }
            // A client that went away is not a server fault (ApiExceptionHandler.handleNotWritable says why).
            if (!DisconnectedClientHelper.isClientDisconnectedException(ex) && !rejectedByTomcat(ex)) {
                LOGGER.error("Unhandled exception in {} {}", request.getMethod(), route, ex);
            }
            throw ex;
        }
    }


    /**
     * Redis failed the session filter. A handler's exception never matches, since the DispatcherServlet wraps it in a
     * ServletException, and neither does a failed statement of the login's own (over its SQLException), which stays a
     * 500 unless AppConfig answered it.
     */
    private static boolean sessionStoreFailed(Exception ex) {
        return ex instanceof DataAccessException && !(ex.getCause() instanceof SQLException);
    }


    /**
     * The session is saved after the handler, so the buffer may hold an answer already. That answer goes, with the
     * headers that describe it, and so does a sign-out's Set-Cookie: the session it failed to delete still lives, and
     * a retry needs the cookie.
     */
    private void answerUnavailable(HttpServletRequest request, HttpServletResponse response) throws IOException {
        response.resetBuffer();
        for (String header : List.of(HttpHeaders.ETAG, HttpHeaders.CONTENT_LENGTH, HttpHeaders.SET_COOKIE)) {
            response.setHeader(header, null);
        }
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        response.setHeader(HttpHeaders.RETRY_AFTER, "1");
        errorResponseWriter.write(
                request,
                response,
                HttpStatus.SERVICE_UNAVAILABLE,
                "SERVICE_UNAVAILABLE",
                "Service temporarily unavailable, please retry"
        );
        if (request.isAsyncStarted()) {
            // The push stream: the container ends an async request for an exception, but this one is not rethrown.
            request.getAsyncContext().complete();
        }
    }


    /**
     * The client's errors that Tomcat's StandardWrapperValve logs at DEBUG only: a body it could not read
     * ({@link BadRequestException}, which ClientAbortException extends, also as a ServletException's root cause) and
     * parameters it could not parse ({@link InvalidParameterException}: malformed, too many, or a form over its size
     * limit, answered 400 or 413; its message quotes the client's text).
     */
    private static boolean rejectedByTomcat(Exception ex) {
        Throwable cause = ex instanceof ServletException ? NestedExceptionUtils.getRootCause(ex) : ex;
        return cause instanceof BadRequestException || ex instanceof InvalidParameterException;
    }


    private String currentTraceId() {
        Tracer currentTracer = tracer.getIfAvailable();
        Span span = currentTracer == null ? null : currentTracer.currentSpan();
        if (span == null) {
            return null;
        }
        String traceId = span.context().traceId();
        return traceId == null || traceId.isBlank() ? null : traceId;
    }


    private String resolveTraceId(HttpServletRequest request) {
        String headerValue = request.getHeader(TRACE_ID_HEADER);
        if (headerValue != null && headerValue.matches("^[A-Za-z0-9._-]{8,128}$")) {
            return headerValue;
        }
        return UUID.randomUUID().toString();
    }
}
