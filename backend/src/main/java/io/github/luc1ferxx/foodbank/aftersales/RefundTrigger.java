package io.github.luc1ferxx.foodbank.aftersales;


/**
 * The steps of a refund, each declared once in {@link RefundStateMachine}.
 */
public enum RefundTrigger {
    /**
     * The executor claims a due PENDING refund for one gateway call; the call counts as an attempt.
     */
    CLAIM,
    /**
     * Renew an expired lease for a lookup, even when the last permitted submission may have succeeded.
     */
    RECLAIM,
    /** An ambiguous result needs a lookup, with a separate budget from the submission attempts. */
    DEFER_RECONCILIATION,
    /**
     * The gateway refunded the amount.
     */
    SUCCEED,
    /**
     * The gateway call failed and may be retried: back to PENDING with a backoff, while attempts are left.
     */
    RETRY_LATER,
    /**
     * The gateway call failed for good, the attempts are used up, or the refund no longer matches its case: FAILED,
     * for an admin to look at.
     */
    GIVE_UP,
    /**
     * An admin retries a FAILED refund (POST /admin/refunds/{refundId}/retry); the attempts start over.
     */
    ADMIN_RETRY
}
