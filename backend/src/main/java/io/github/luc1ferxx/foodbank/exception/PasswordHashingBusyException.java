package io.github.luc1ferxx.foodbank.exception;


/**
 * No password could be hashed or checked right now: every password-hash thread of OffCarrierPasswordEncoder
 * was busy with as many more waiting as its queue takes, the encoder was closed, or the caller was interrupted while
 * it waited. The password was not judged right or wrong, so the request answers 503 SERVICE_UNAVAILABLE with
 * Retry-After and a login counts no failed attempt.
 *
 * <p>It lives here and not next to the encoder: ApiExceptionHandler (error) answers it, and the security package
 * already imports error, which must not import security back.
 */
public class PasswordHashingBusyException extends RuntimeException {

    private static final long serialVersionUID = 1L;


    public PasswordHashingBusyException(String message, Throwable cause) {
        super(message, cause);
    }
}
