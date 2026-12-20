package io.github.luc1ferxx.foodbank.error;


import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.exception.HotItemBusyException;
import io.github.luc1ferxx.foodbank.exception.PasswordHashingBusyException;
import io.github.luc1ferxx.foodbank.exception.ResourceNotFoundException;
import io.github.luc1ferxx.foodbank.ids.IdGeneratorUnavailableException;
import io.github.luc1ferxx.foodbank.model.ApiErrorResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.web.util.DisconnectedClientHelper;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.http.converter.HttpMessageNotWritableException;


import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.List;


@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger LOGGER = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** PostgreSQL's character_not_in_repertoire, its answer to U+0000 in a text value. */
    private static final String NUL_IN_TEXT_SQL_STATE = "22021";

    private final ApiErrorResponseFactory errorResponseFactory;


    public ApiExceptionHandler(ApiErrorResponseFactory errorResponseFactory) {
        this.errorResponseFactory = errorResponseFactory;
    }


    /**
     * A {@code @Valid} body alone fails with MethodArgumentNotValidException. Once a controller parameter carries a
     * constraint, Spring MVC validates the whole method and fails with HandlerMethodValidationException, also for a
     * {@code @Valid} body next to it; no parameter has one today, and ApiExceptionHandlerMethodValidationTests pins the
     * answer the first will get. ConstraintViolationException would come from a {@code @Validated} bean (none exists).
     */
    @ExceptionHandler({
            MethodArgumentNotValidException.class,
            HandlerMethodValidationException.class,
            ConstraintViolationException.class
    })
    public ResponseEntity<ApiErrorResponse> handleValidation(Exception ex, HttpServletRequest request) {
        return build("VALIDATION_FAILED", "Request validation failed", HttpStatus.BAD_REQUEST, request);
    }


    @ExceptionHandler(BadRequestException.class)
    public ResponseEntity<ApiErrorResponse> handleBadRequest(BadRequestException ex, HttpServletRequest request) {
        return build(ex.getCode(), safeMessage(ex, "Bad request"), HttpStatus.BAD_REQUEST, request);
    }


    /**
     * Names only the header: the framework's message also names the Java type of the controller's parameter.
     */
    @ExceptionHandler(MissingRequestHeaderException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingHeader(
            MissingRequestHeaderException ex,
            HttpServletRequest request
    ) {
        return build(
                BadRequestException.DEFAULT_CODE,
                "Missing request header '" + ex.getHeaderName() + "'",
                HttpStatus.BAD_REQUEST,
                request
        );
    }


    /**
     * Names only the parameter, as for a missing header. No mapping has a required one today;
     * ApiExceptionHandlerMissingParameterTests pins the answer the first will get.
     */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    public ResponseEntity<ApiErrorResponse> handleMissingParameter(
            MissingServletRequestParameterException ex,
            HttpServletRequest request
    ) {
        return build(
                BadRequestException.DEFAULT_CODE,
                "Missing request parameter '" + ex.getParameterName() + "'",
                HttpStatus.BAD_REQUEST,
                request
        );
    }


    /**
     * A fixed message: the framework's names the controller method's full Java signature for a missing body, and
     * Jackson's quotes the input and the Java types for a malformed one.
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ApiErrorResponse> handleUnreadableBody(
            HttpMessageNotReadableException ex,
            HttpServletRequest request
    ) {
        return build(
                BadRequestException.DEFAULT_CODE,
                "Malformed or missing request body",
                HttpStatus.BAD_REQUEST,
                request
        );
    }


    /**
     * Names only the parameter: the framework's message quotes the rejected value and the Java types.
     */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ApiErrorResponse> handleTypeMismatch(
            MethodArgumentTypeMismatchException ex,
            HttpServletRequest request
    ) {
        return build(
                BadRequestException.DEFAULT_CODE,
                "Invalid value for parameter '" + ex.getName() + "'",
                HttpStatus.BAD_REQUEST,
                request
        );
    }


    /**
     * PostgreSQL refuses U+0000 in text with SQL state 22021 (H2 stores it), which Spring translates to
     * DataIntegrityViolationException: a NUL in a free-text field, such as an after-sales description or a rider's
     * phone, is the client's error, not a 500, and its write has rolled back by the time this runs. Any other integrity
     * violation is rethrown as it is, as in handleNotWritable, so it keeps the answer it had.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiErrorResponse> handleDataIntegrityViolation(
            DataIntegrityViolationException ex,
            HttpServletRequest request
    ) {
        for (Throwable cause = ex.getCause(); cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException && NUL_IN_TEXT_SQL_STATE.equals(sqlException.getSQLState())) {
                return build(
                        BadRequestException.DEFAULT_CODE,
                        "Text must not contain the NUL character",
                        HttpStatus.BAD_REQUEST,
                        request
                );
            }
        }
        throw ex;
    }


    @ExceptionHandler(ConflictException.class)
    public ResponseEntity<ApiErrorResponse> handleConflict(ConflictException ex, HttpServletRequest request) {
        return build(ex.getCode(), safeMessage(ex, "Conflict"), HttpStatus.CONFLICT, request);
    }


    @ExceptionHandler({ResourceNotFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<ApiErrorResponse> handleNotFound(Exception ex, HttpServletRequest request) {
        return build("NOT_FOUND", safeMessage(ex, "Resource not found"), HttpStatus.NOT_FOUND, request);
    }


    @ExceptionHandler(AuthenticationException.class)
    public ResponseEntity<ApiErrorResponse> handleAuthentication(AuthenticationException ex, HttpServletRequest request) {
        return build("UNAUTHORIZED", "Authentication required", HttpStatus.UNAUTHORIZED, request);
    }


    @ExceptionHandler(AccessDeniedException.class)
    public ResponseEntity<ApiErrorResponse> handleAccessDenied(AccessDeniedException ex, HttpServletRequest request) {
        return build("FORBIDDEN", "Access denied", HttpStatus.FORBIDDEN, request);
    }


    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ApiErrorResponse> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException ex,
            HttpServletRequest request
    ) {
        return build("METHOD_NOT_ALLOWED", safeMessage(ex, "Method not allowed"), HttpStatus.METHOD_NOT_ALLOWED, request);
    }


    /**
     * The types handleDatabaseUnavailable and handleDatabaseBusy answer with 503: keep it the union of their
     * {@code @ExceptionHandler} lists. AppConfig's login handlers run in the security filter chain, which this advice
     * does not reach, and look for these types in an exception's cause chain.
     */
    public static final List<Class<? extends Exception>> DATABASE_BUSY = List.of(
            CannotGetJdbcConnectionException.class,
            CannotCreateTransactionException.class,
            SQLTransientConnectionException.class,
            PessimisticLockingFailureException.class,
            QueryTimeoutException.class
    );


    /**
     * HikariCP throws SQLTransientConnectionException when no connection frees up within its
     * connection-timeout. Spring wraps it in CannotGetJdbcConnectionException (plain JDBC access) or
     * CannotCreateTransactionException (@Transactional), and nested causes are matched too. Answering
     * 503 tells clients and dashboards the request was shed under load, not that it hit a bug.
     */
    @ExceptionHandler({
            CannotGetJdbcConnectionException.class,
            CannotCreateTransactionException.class,
            SQLTransientConnectionException.class
    })
    public ResponseEntity<ApiErrorResponse> handleDatabaseUnavailable(Exception ex, HttpServletRequest request) {
        return build(
                "SERVICE_UNAVAILABLE",
                "Service temporarily unavailable, please retry",
                HttpStatus.SERVICE_UNAVAILABLE,
                request
        );
    }


    /**
     * A statement waited longer than lock_timeout for a lock (on PostgreSQL a CannotAcquireLockException, see
     * JdbcConfig; on H2 a QueryTimeoutException), lost a deadlock, or ran past statement_timeout
     * (QueryTimeoutException, also a Redis command timeout). The transaction rolled back, so the client can retry, with
     * the same Idempotency-Key. One WARN line, since no metric tells these 503s from the pool's (Hikari counts those),
     * with the route template, never the raw URI (log injection).
     */
    @ExceptionHandler({PessimisticLockingFailureException.class, QueryTimeoutException.class})
    public ResponseEntity<ApiErrorResponse> handleDatabaseBusy(DataAccessException ex, HttpServletRequest request) {
        return busy("Database busy", ex, request);
    }


    /**
     * A signup, or an admin's new staff login, found every password-hash thread busy and their queue full
     * (OffCarrierPasswordEncoder). The password was not hashed and nothing was written, so the client can retry: the
     * answer of a busy database, under a WARN line of its own. A login gets the same from AppConfig's failure handler.
     */
    @ExceptionHandler(PasswordHashingBusyException.class)
    public ResponseEntity<ApiErrorResponse> handlePasswordHashingBusy(
            PasswordHashingBusyException ex,
            HttpServletRequest request
    ) {
        return busy("Password hashing busy", ex, request);
    }


    @ExceptionHandler(HotItemBusyException.class)
    public ResponseEntity<ApiErrorResponse> handleHotItemBusy(HotItemBusyException ex, HttpServletRequest request) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(errorResponseFactory.create("STOCK_BUSY", ex.getMessage(), HttpStatus.SERVICE_UNAVAILABLE, request));
    }


    /**
     * @param what the start of the WARN line, which names what was busy
     */
    private ResponseEntity<ApiErrorResponse> busy(String what, RuntimeException ex, HttpServletRequest request) {
        Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        LOGGER.warn(
                "{}, answered 503: {} {}: {}",
                what,
                request.getMethod(),
                route != null ? route : "?",
                ex.toString()
        );
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(errorResponseFactory.create(
                        "SERVICE_UNAVAILABLE",
                        "Service temporarily unavailable, please retry",
                        HttpStatus.SERVICE_UNAVAILABLE,
                        request
                ));
    }


    /**
     * Checkout could not get an order number: no Snowflake worker id lease is held (the database was unreachable for
     * longer than the lease TTL) or the clock stepped back further than app.ids.max-clock-backward. Both pass, so the
     * client retries, with the same Idempotency-Key.
     */
    @ExceptionHandler(IdGeneratorUnavailableException.class)
    public ResponseEntity<ApiErrorResponse> handleIdGeneratorUnavailable(
            IdGeneratorUnavailableException ex,
            HttpServletRequest request
    ) {
        return build(
                "SERVICE_UNAVAILABLE",
                "Service temporarily unavailable, please retry",
                HttpStatus.SERVICE_UNAVAILABLE,
                request
        );
    }


    /**
     * The client went away while the body was written: a console's read aborted by a filter change or a command, or by
     * a reload once it ran 30 s, a closed tab. Jackson's write then ends in HttpMessageNotWritableException over the
     * "Broken pipe" IOException, which no handler covered, so DefaultHandlerExceptionResolver answered it, and its
     * answer for a committed response is the WARN "Ignoring exception, response committed already" (912 lines in two
     * minutes once). A client that left is not a server fault: one DEBUG line, no stack trace, nothing written,
     * whether or not the response is committed. Any other write failure is rethrown as it is:
     * ExceptionHandlerExceptionResolver takes a handler that throws the original exception as not having handled it
     * and logs nothing for it, so the next resolver answers 500 as before.
     */
    @ExceptionHandler(HttpMessageNotWritableException.class)
    public void handleNotWritable(HttpMessageNotWritableException ex, HttpServletRequest request) {
        if (!DisconnectedClientHelper.isClientDisconnectedException(ex)) {
            throw ex;
        }
        // The route template the request matched, never the raw URI: a client-chosen string in a log line is log
        // injection (CodeQL java/log-injection). The handler ran, so the pattern is set; "?" only for a test request.
        Object route = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        LOGGER.debug(
                "Client went away while the response was written: {} {}: {}",
                request.getMethod(),
                route != null ? route : "?",
                ex.toString()
        );
    }


    private ResponseEntity<ApiErrorResponse> build(
            String code,
            String message,
            HttpStatus status,
            HttpServletRequest request
    ) {
        return ResponseEntity.status(status)
                .body(errorResponseFactory.create(code, message, status, request));
    }


    private String safeMessage(Exception ex, String fallback) {
        String message = ex.getMessage();
        return message == null || message.isBlank() ? fallback : message;
    }
}
