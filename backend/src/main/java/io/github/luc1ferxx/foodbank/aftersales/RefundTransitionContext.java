package io.github.luc1ferxx.foodbank.aftersales;


import java.time.LocalDateTime;
import java.util.Objects;


/**
 * RECLAIM reads the lease, RETRY_LATER reads the submission budget. Other steps need no context.
 *
 * @param current     the refund as locked by the caller
 * @param now         the time of the step, read after the refund was locked
 * @param maxAttempts the submission attempts a refund may make before only lookups are allowed
 *                    ({@code app.after-sales.refund.max-attempts})
 */
public record RefundTransitionContext(RefundEntity current, LocalDateTime now, int maxAttempts) {

    public RefundTransitionContext {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(now, "now");
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("A refund needs at least one attempt, got " + maxAttempts);
        }
    }


    /**
     * True once the lease of the PROCESSING refund ran out ({@code claimed_until <= now}), the moment the claim query
     * returns it again.
     */
    public boolean leaseExpired() {
        // Set on every PROCESSING refund (chk_refund_processing); the guard only runs on those.
        LocalDateTime claimedUntil = Objects.requireNonNull(current.claimedUntil(), "A PROCESSING refund has a lease");
        return !claimedUntil.isAfter(now);
    }


    /**
     * True while the submission attempts made so far are fewer than {@link #maxAttempts}: another
     * gateway call is allowed.
     */
    public boolean attemptsLeft() {
        return current.attempts() < maxAttempts;
    }
}
