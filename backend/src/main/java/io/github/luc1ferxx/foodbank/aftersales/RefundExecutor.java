package io.github.luc1ferxx.foodbank.aftersales;


import io.github.luc1ferxx.foodbank.entity.OrderPaymentEntity;
import io.github.luc1ferxx.foodbank.money.Money;
import io.github.luc1ferxx.foodbank.observability.ApplicationMetricsService;
import io.github.luc1ferxx.foodbank.repository.OrderPaymentRepository;
import io.github.luc1ferxx.foodbank.statemachine.Decision;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;


import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;


/**
 * Executes the refunds of the cases in REFUNDING (ADR 0002 D8, sections 5.4 and 9, with 19.4, 19.9, 19.10 and 24), one
 * refund at a time and each in three parts:
 * <ol>
 *     <li>The claim transaction takes the next due refund with FOR UPDATE SKIP LOCKED
 *     ({@link RefundRepository#claimNextDue}): a PROCESSING refund whose lease expired because its executor died or
 *     stalled (RECLAIM), or else a PENDING one whose next operation is due (CLAIM). Each lease covers one
 *     submission or one lookup. Expired leases and uncertain responses are looked up, including on the last
 *     permitted submission. Before either operation the refund is checked against the case and capture.
 *     A mismatch gives up the refund for manual review without calling the gateway. When this transaction
 *     fails after the claim (it rolls back), only that refund backs off: in a transaction of its own and at the version
 *     claimed, its next attempt (or its expired lease's end) moves app.after-sales.refund.retry-backoff ahead with the
 *     failure as last_error, and the refunds behind it are still executed. Once app.after-sales.refund.max-claim-failures
 *     claims of a refund failed in a row, the last one gives it up (FAILED) instead, in that transaction.</li>
 *     <li>The gateway is called outside any transaction and waited for at most app.after-sales.refund-gateway.timeout,
 *     which must be shorter than the lease (19.10, checked at startup), so another executor does not reclaim a refund
 *     whose call may still succeed. A timeout, an exception or no answer schedules reconciliation. A timed-out
 *     call is interrupted; if it ignores that, it may still reach the gateway after the refund was reclaimed, which the
 *     gateway's idempotency per gateway_key makes harmless. The calls run on at most
 *     app.after-sales.refund-gateway.max-threads threads ({@link RefundGatewayThreads}), one reserved before each
 *     claim: while every thread is held by a call that outlived its timeout, a run claims nothing.</li>
 *     <li>The record transaction locks the refund. A refund whose version moved since the claim was reclaimed by
 *     another executor after this lease expired; this result is discarded (superseded), and the gateway, idempotent per
 *     key, gives the other attempt the same answer. Otherwise a success marks the refund SUCCEEDED and then, under the
 *     case's row lock, takes REFUND_SUCCEEDED through the single writer: the case becomes REFUNDED with its
 *     refunded_amount, its history row and its aftersales.case_refunded event. A retryable failure moves the refund
 *     back to PENDING after an exponential backoff, while attempts are left; a permanent failure, or one with no
 *     attempt left, gives it up (FAILED) with its error, for an admin to retry. A FAILED refund leaves its case in
 *     REFUNDING.</li>
 * </ol>
 * Lock order of the record transaction: the refund, the case, the case's outbox sequence row. Every other writer that
 * holds a case row only inserts a new refund and never waits for an existing one, so no cycle forms.
 *
 * <p>A result that cannot be recorded (its transaction failed) leaves the refund PROCESSING until its lease expires,
 * when the executor looks up the same key. Every refund handled counts once in
 * onlineorder.aftersales.refunds, after its transaction committed. The gateway threads show as the gauges
 * {@value #GATEWAY_THREADS_BUSY} and {@value #GATEWAY_THREADS_MAX}, and every run that claimed nothing because all of
 * them were held counts in onlineorder.aftersales.refund_gateway.saturated.
 */
@Service
public final class RefundExecutor implements DisposableBean, MeterBinder {

    static final String SUCCEEDED = "succeeded";

    static final String RETRIED = "retried";

    static final String FAILED = "failed";

    static final String SUPERSEDED = "superseded";

    static final String UNRECORDED = "unrecorded";

    static final String SKIPPED = "skipped";

    static final String BACKED_OFF = "backed_off";

    /**
     * The longest last_error kept (section 9).
     */
    static final int MAX_ERROR_LENGTH = 1000;

    static final String GATEWAY_THREAD_PREFIX = "refund-gateway-";

    /**
     * The gateway threads running or reserved for a call, those held by calls that outlived their timeout included.
     */
    static final String GATEWAY_THREADS_BUSY = "onlineorder.aftersales.refund_gateway.threads.busy";

    /**
     * app.after-sales.refund-gateway.max-threads: once {@value #GATEWAY_THREADS_BUSY} reaches it, no refund is claimed.
     */
    static final String GATEWAY_THREADS_MAX = "onlineorder.aftersales.refund_gateway.threads.max";

    private static final Logger LOGGER = LoggerFactory.getLogger(RefundExecutor.class);

    private final RefundRepository refundRepository;
    private final AfterSalesCaseRepository caseRepository;
    private final OrderPaymentRepository orderPaymentRepository;
    private final AfterSalesTransitions transitions;
    private final RefundGateway gateway;
    private final ApplicationMetricsService metricsService;
    private final TransactionTemplate transactionTemplate;
    private final Settings settings;
    private final Supplier<LocalDateTime> clock;
    private final RefundGatewayThreads gatewayThreads;
    private final RefundGatewayCircuit circuit;
    /**
     * Whether the last run ended because every gateway thread was held, so that only the start and the end of such a
     * stretch are logged.
     */
    private final AtomicBoolean gatewayThreadsHeld = new AtomicBoolean();


    @Autowired
    public RefundExecutor(
            RefundRepository refundRepository,
            AfterSalesCaseRepository caseRepository,
            OrderPaymentRepository orderPaymentRepository,
            AfterSalesTransitions transitions,
            RefundGateway gateway,
            ApplicationMetricsService metricsService,
            PlatformTransactionManager transactionManager,
            @Value("${app.after-sales.poller.batch-size:100}") int batchSize,
            @Value("${app.after-sales.refund.max-attempts:8}") int maxAttempts,
            @Value("${app.after-sales.refund.retry-backoff:10s}") Duration retryBackoff,
            @Value("${app.after-sales.refund.retry-backoff-max:10m}") Duration retryBackoffMax,
            @Value("${app.after-sales.refund.claim-timeout:60s}") Duration claimTimeout,
            @Value("${app.after-sales.refund.max-claim-failures:10}") int maxClaimFailures,
            @Value("${app.after-sales.refund.max-reconciliation-attempts:8}") int maxReconciliationAttempts,
            @Value("${app.after-sales.refund-gateway.timeout:10s}") Duration gatewayTimeout,
            @Value("${app.after-sales.refund-gateway.max-threads:4}") int gatewayThreads,
            @Value("${app.after-sales.refund-gateway.failure-threshold:0}") int threshold,
            @Value("${app.after-sales.refund-gateway.open-duration:30s}") Duration cooldown
    ) {
        this(refundRepository, caseRepository, orderPaymentRepository, transitions, gateway, metricsService,
                transactionManager,
                new Settings(batchSize, maxAttempts, retryBackoff, retryBackoffMax, claimTimeout, gatewayTimeout,
                        gatewayThreads, maxClaimFailures, maxReconciliationAttempts),
                LocalDateTime::now, new RefundGatewayCircuit(threshold, cooldown, System::nanoTime));
    }


    RefundExecutor(
            RefundRepository refundRepository,
            AfterSalesCaseRepository caseRepository,
            OrderPaymentRepository orderPaymentRepository,
            AfterSalesTransitions transitions,
            RefundGateway gateway,
            ApplicationMetricsService metricsService,
            PlatformTransactionManager transactionManager,
            Settings settings,
            Supplier<LocalDateTime> clock
    ) {
        this(refundRepository, caseRepository, orderPaymentRepository, transitions, gateway, metricsService,
                transactionManager, settings, clock, new RefundGatewayCircuit(0, Duration.ofSeconds(30), System::nanoTime));
    }


    RefundExecutor(RefundRepository refundRepository, AfterSalesCaseRepository caseRepository,
                   OrderPaymentRepository orderPaymentRepository, AfterSalesTransitions transitions,
                   RefundGateway gateway, ApplicationMetricsService metricsService,
                   PlatformTransactionManager transactionManager, Settings settings,
                   Supplier<LocalDateTime> clock, RefundGatewayCircuit circuit) {
        this.circuit = circuit;
        this.refundRepository = refundRepository;
        this.caseRepository = caseRepository;
        this.orderPaymentRepository = orderPaymentRepository;
        this.transitions = transitions;
        this.gateway = gateway;
        this.metricsService = metricsService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        this.settings = Objects.requireNonNull(settings, "settings");
        this.clock = AfterSalesClock.inMicros(clock);
        this.gatewayThreads = RefundGatewayThreads.create(this.settings.gatewayThreads(), GATEWAY_THREAD_PREFIX);
    }


    /**
     * Executes the due refunds, expired leases first, until none is due, the batch size is reached or the thread is
     * interrupted. A claim that fails ends the run with its exception; a refund that fails after its claim, or whose
     * result cannot be recorded, does not.
     *
     * @return the number of refunds claimed, whatever their outcome, at most the batch size
     */
    public int runDueRefunds() {
        return runDueRefundsWithin(TickBudget.UNLIMITED);
    }


    /**
     * {@link #runDueRefunds()} within a poller tick: no further refund is claimed once {@code budget} is spent, after
     * the first one. Nor once every gateway thread is held by a call that outlived its timeout.
     */
    int runDueRefundsWithin(TickBudget budget) {
        int handled = 0;
        while (handled < settings.batchSize() && !Thread.currentThread().isInterrupted()
                && (handled == 0 || !budget.spent())) {
            RefundGatewayThreads.Reservation thread = gatewayThreads.reserve();
            if (thread == null) {
                metricsService.recordAfterSalesRefundGatewaySaturated();
                if (gatewayThreadsHeld.compareAndSet(false, true)) {
                    LOGGER.warn("All {} refund gateway threads are held by calls that did not return within their "
                            + "timeout; no refund is claimed until one of them returns", settings.gatewayThreads());
                }
                return handled;
            }
            if (gatewayThreadsHeld.compareAndSet(true, false)) {
                LOGGER.info("A refund gateway thread is free again; due refunds are claimed again");
            }
            Next next;
            try (var permit = circuit.acquire()) {
                if (permit == null) {
                    return handled;
                }
                next = executeNext(thread, permit);
            } finally {
                thread.release();
            }
            if (next == Next.NONE_DUE) {
                return handled;
            }
            handled++;
            if (next == Next.END_RUN) {
                return handled;
            }
        }
        return handled;
    }


    @Override
    public void destroy() {
        gatewayThreads.shutdownNow();
    }


    @Override
    public void bindTo(MeterRegistry registry) {
        circuit.bindTo(registry);
        Gauge.builder(GATEWAY_THREADS_BUSY, this, RefundExecutor::busyGatewayThreads)
                .description("Refund gateway threads running or reserved for a call")
                .register(registry);
        Gauge.builder(GATEWAY_THREADS_MAX, this, executor -> executor.settings.gatewayThreads())
                .description("Refund gateway threads at most (app.after-sales.refund-gateway.max-threads)")
                .register(registry);
        registry.counter(ApplicationMetricsService.AFTER_SALES_REFUND_GATEWAY_SATURATED);
    }


    Settings settings() {
        return settings;
    }


    /**
     * @return the gateway threads neither running nor reserved for a call
     */
    int freeGatewayThreads() {
        return gatewayThreads.freeThreads();
    }


    private int busyGatewayThreads() {
        return settings.gatewayThreads() - gatewayThreads.freeThreads();
    }


    /**
     * Claims the next due refund and, unless the claim transaction finished it, calls the gateway for it on the
     * reserved thread and records the answer. Counts its outcome.
     */
    private Next executeNext(RefundGatewayThreads.Reservation thread, RefundGatewayCircuit.Permit permit) {
        AtomicReference<RefundEntity> claimedRow = new AtomicReference<>();
        Claim claim;
        try {
            claim = transactionTemplate.execute(status -> claimNextDue(claimedRow));
        } catch (RuntimeException ex) {
            RefundEntity due = claimedRow.get();
            if (due == null) {
                // The claim itself failed (database unavailable): leave the rest to the next run.
                throw ex;
            }
            backOff(due, ex);
            return Next.GO_ON;
        }
        if (claim == null) {
            return Next.NONE_DUE;
        }
        if (claim.outcome() != null) {
            metricsService.recordAfterSalesRefund(claim.outcome());
            // A skipped refund would be claimed again at once; the next run has a later clock.
            return SKIPPED.equals(claim.outcome()) ? Next.END_RUN : Next.GO_ON;
        }
        RefundEntity claimed = claim.refund();
        RefundGatewayResult result;
        try {
            result = call(thread, claimed);
            permit.record(result);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            LOGGER.info("Refund {} stopped waiting for the gateway on attempt {}; it is reclaimed after its lease "
                    + "ends at {}", claimed.id(), claimed.attempts(), claimed.claimedUntil());
            metricsService.recordAfterSalesRefund(UNRECORDED);
            return Next.END_RUN;
        }
        String outcome;
        try {
            outcome = transactionTemplate.execute(status -> record(claimed, result));
        } catch (RuntimeException ex) {
            LOGGER.warn("The result {} of refund {} (case {}, attempt {}) could not be recorded; it is reclaimed "
                            + "after its lease ends at {}",
                    result, claimed.id(), claimed.caseId(), claimed.attempts(), claimed.claimedUntil(), ex);
            outcome = UNRECORDED;
        }
        metricsService.recordAfterSalesRefund(outcome);
        if (claimed.reconciliationAttempts() != null) {
            metricsService.recordAfterSalesRefundLookup(outcome);
        }
        return Next.GO_ON;
    }


    /**
     * The claim transaction: claims the next due refund and either leases it for a gateway call or, when it must not
     * be called, finishes it here.
     *
     * @param claimedRow receives the claimed refund as read, for a back-off should this transaction fail after the
     *                   claim
     * @return null when no refund is due
     */
    private Claim claimNextDue(AtomicReference<RefundEntity> claimedRow) {
        // The claim skips locked rows instead of waiting, so the time read before it is the time of its lock; the
        // query and the guards see the same lease.
        LocalDateTime now = clock.get();
        RefundEntity due = refundRepository.claimNextDue(now);
        if (due == null) {
            return null;
        }
        claimedRow.set(due);
        RefundStatus status = RefundStatus.valueOf(due.status());
        RefundTrigger trigger = status == RefundStatus.PROCESSING ? RefundTrigger.RECLAIM : RefundTrigger.CLAIM;
        Decision<RefundStatus, RefundTrigger> decision = decide(status, trigger, due, now);
        if (!(decision instanceof Decision.Apply<RefundStatus, RefundTrigger>)) {
            LOGGER.warn("Refund {} was claimed in {} but {} was not applied: {}", due.id(), status, trigger, decision);
            return new Claim(null, SKIPPED);
        }
        // The executor might have died after the provider committed. No further submission is allowed
        // until an authoritative lookup of the same key rules out a credit.
        boolean lookup = trigger == RefundTrigger.RECLAIM || due.reconciliationAttempts() != null
                || due.attempts() >= settings.maxAttempts();
        int attempts = lookup ? due.attempts() : due.attempts() + 1;
        int previousLookups = Objects.requireNonNullElse(due.reconciliationAttempts(), 0);
        if (previousLookups >= settings.maxReconciliationAttempts()) {
            giveUp(due, RefundStatus.PROCESSING, "Unknown outcome after " + previousLookups
                    + " lookups without a recorded result. Check the gateway manually", attempts, now);
            return new Claim(null, FAILED);
        }
        String mismatch = mismatch(due);
        if (mismatch != null) {
            // Given up after the claim, without calling the gateway: CLAIM or RECLAIM, then GIVE_UP from PROCESSING.
            giveUp(due, RefundStatus.PROCESSING, mismatch, attempts, now);
            return new Claim(null, FAILED);
        }
        RefundEntity claimed = refundRepository.save(moved(due, RefundStatus.PROCESSING, attempts, null,
                now.plus(settings.claimTimeout()), null, due.lastError(), null, now,
                lookup ? previousLookups + 1 : null));
        return new Claim(claimed, null);
    }


    /**
     * Section 19.4, before any money moves: the refund's case is in REFUNDING, the refund is of exactly the case's
     * approved amount, and the payment it names captured at least that much in the same currency. The composite key of
     * refunds and the opening rules already ensure it; this is the last check before the gateway.
     *
     * @return why the refund must not be paid, or null when it matches
     */
    private String mismatch(RefundEntity refund) {
        Money amount = Money.of(refund.amount(), refund.currency());
        AfterSalesCaseEntity refundCase = caseRepository.findById(refund.caseId())
                .orElseThrow(() -> new IllegalStateException("Refund " + refund.id() + " has no case"));
        if (!refund.orderId().equals(refundCase.orderId()) || !refund.customerId().equals(refundCase.customerId())
                || !refund.gatewayKey().equals(AfterSalesTransitions.GATEWAY_KEY_PREFIX + refundCase.id())) {
            return "The refund does not match the order, customer or gateway key of case " + refundCase.id();
        }
        if (!AfterSalesStatus.REFUNDING.name().equals(refundCase.status())) {
            return "Case " + refundCase.id() + " is " + refundCase.status() + ", not REFUNDING";
        }
        if (refundCase.approvedAmount() == null
                || !amount.equals(Money.of(refundCase.approvedAmount(), refundCase.currency()))) {
            return "The refund of " + amount + " is not the approved amount " + refundCase.approvedAmount() + " "
                    + refundCase.currency() + " of case " + refundCase.id();
        }
        OrderPaymentEntity payment = orderPaymentRepository.findByOrderId(refund.orderId()).orElse(null);
        if (payment == null) {
            return "Order " + refund.orderId() + " has no captured payment";
        }
        if (!refund.customerId().equals(payment.customerId()) || !OrderPaymentEntity.CAPTURED.equals(payment.status())) {
            return "The payment is not a capture for the customer of this refund";
        }
        if (!payment.providerReference().equals(refund.paymentReference())) {
            return "The refund names the payment " + refund.paymentReference() + " but order " + refund.orderId()
                    + " was paid by " + payment.providerReference();
        }
        Money captured = payment.captured();
        if (!captured.currency().equals(amount.currency()) || amount.isGreaterThan(captured)) {
            return "The refund of " + amount + " exceeds the " + captured + " captured by payment "
                    + payment.providerReference();
        }
        return null;
    }


    /**
     * Backs off a refund whose claim transaction failed after the claim, in a transaction of its own: the claim's
     * transaction rolled back. Its next attempt, or the end of its expired lease, moves the retry backoff ahead with
     * the failure as last_error and one more failed claim, only while the refund is still at the version that was
     * claimed; one that moved on meanwhile (an admin, or another executor once this one's claim was rolled back) is
     * left as it is. No call was made, so its status and attempts stay. Counted as backed_off, unless this was the
     * max-claim-failures-th failed claim in a row: then the refund is given up instead.
     */
    private void backOff(RefundEntity due, RuntimeException failure) {
        String error = truncate("The claim of attempt " + (due.attempts() + 1) + " failed: " + failure);
        int failures = due.claimFailures() + 1;
        if (failures >= settings.maxClaimFailures() && giveUpAfterFailedClaims(due, failures, error)) {
            metricsService.recordAfterSalesRefund(FAILED);
            return;
        }
        LocalDateTime now = clock.get();
        LocalDateTime retryAt = now.plus(settings.retryBackoff());
        LOGGER.warn("The claim of refund {} of case {} (order {}) failed before attempt {}; retrying at {}", due.id(),
                due.caseId(), due.orderId(), due.attempts() + 1, retryAt, failure);
        try {
            Integer rows = transactionTemplate.execute(status ->
                    RefundStatus.PROCESSING.name().equals(due.status())
                            ? refundRepository.backOffExpiredLease(due.id(), due.version(), retryAt, error, now)
                            : refundRepository.backOffPending(due.id(), due.version(), retryAt, error, now));
            if (!Objects.equals(rows, 1)) {
                LOGGER.info("Refund {} moved on from version {} before its failed claim backed off; it is left as "
                        + "it is", due.id(), due.version());
            }
        } finally {
            metricsService.recordAfterSalesRefund(BACKED_OFF);
        }
    }


    /**
     * Gives up a refund whose claim failed for the max-claim-failures-th time in a row, in a transaction of its own and
     * only while it is still at the version claimed: a PENDING one is claimed and given up (CLAIM, then GIVE_UP from
     * PROCESSING, as a refund that fails its checks), an expired lease is given up. No call was made, so its attempts
     * stay. An admin retry starts it over.
     *
     * @return whether it was given up; false when it moved on meanwhile or the give-up failed too, and it backs off
     */
    private boolean giveUpAfterFailedClaims(RefundEntity due, int failures, String error) {
        try {
            return Boolean.TRUE.equals(transactionTemplate.execute(status -> {
                RefundEntity locked = refundRepository.lockById(due.id());
                if (locked == null || !due.version().equals(locked.version())) {
                    return false;
                }
                LocalDateTime now = clock.get();
                RefundStatus from = RefundStatus.valueOf(locked.status());
                if (from == RefundStatus.PENDING) {
                    requireApplied(decide(from, RefundTrigger.CLAIM, locked, now), locked);
                    from = RefundStatus.PROCESSING;
                }
                giveUp(locked, from, failures + " claims failed in a row; the last one: " + error, locked.attempts(),
                        now);
                return true;
            }));
        } catch (RuntimeException ex) {
            LOGGER.warn("Refund {} of case {} could not be given up after {} failed claims in a row; it backs off",
                    due.id(), due.caseId(), failures, ex);
            return false;
        }
    }


    /**
     * The gateway call, on the reserved thread and outside any transaction, waited for at most the gateway timeout.
     *
     * @throws InterruptedException when the thread was interrupted while waiting; the call is cancelled
     */
    private RefundGatewayResult call(RefundGatewayThreads.Reservation thread, RefundEntity claimed)
            throws InterruptedException {
        RefundGatewayRequest request = new RefundGatewayRequest(
                claimed.gatewayKey(),
                claimed.orderId(),
                Money.of(claimed.amount(), claimed.currency()),
                // An admin retry starts at zero. The preliminary lookup uses the prospective first attempt.
                Math.max(1, claimed.attempts()),
                claimed.paymentReference()
        );
        RefundGatewayThreads.Call call = thread.submit(() ->
                claimed.reconciliationAttempts() == null ? gateway.refund(request) : gateway.lookup(request));
        try {
            RefundGatewayResult result = call.get(settings.gatewayTimeout());
            return result == null
                    ? new RefundGatewayResult.Unknown("The refund gateway answered nothing")
                    : result;
        } catch (TimeoutException ex) {
            // Interrupted; a call that ignores it keeps its thread until it returns.
            call.cancel();
            return new RefundGatewayResult.Unknown(
                    "The refund gateway did not answer within " + settings.gatewayTimeout().toMillis() + " ms");
        } catch (ExecutionException ex) {
            Throwable failure = ex.getCause();
            if (failure instanceof Error error) {
                // Not a gateway answer: the refund stays leased and is reclaimed once the lease ends.
                throw error;
            }
            return new RefundGatewayResult.Unknown(String.valueOf(failure));
        } catch (InterruptedException ex) {
            call.cancel();
            throw ex;
        }
    }


    /**
     * The record transaction: records the gateway's answer on the refund still at its claimed version, and on a
     * success marks its case refunded.
     */
    private String record(RefundEntity claimed, RefundGatewayResult result) {
        RefundEntity locked = refundRepository.lockById(claimed.id());
        if (locked == null || !claimed.version().equals(locked.version())) {
            LOGGER.info("Refund {} (case {}) moved on from version {} after the lease of attempt {} expired; the "
                    + "result {} is discarded", claimed.id(), claimed.caseId(), claimed.version(), claimed.attempts(),
                    result);
            return SUPERSEDED;
        }
        LocalDateTime now = clock.get();
        RefundStatus status = RefundStatus.valueOf(locked.status());
        if (result instanceof RefundGatewayResult.Succeeded succeeded) {
            requireApplied(decide(status, RefundTrigger.SUCCEED, locked, now), locked);
            refundRepository.save(moved(locked, RefundStatus.SUCCEEDED, locked.attempts(), null, null,
                    succeeded.providerReference(), null, now, now));
            AfterSalesTransitions.Step step = transitions.fire(
                    caseRepository.lockById(locked.caseId()),
                    new AfterSalesTransitions.Command(
                            AfterSalesTrigger.REFUND_SUCCEEDED, AfterSalesActor.SYSTEM, null, null, null, null)
            );
            if (!step.applied()) {
                throw new IllegalStateException("Case " + locked.caseId() + " of refund " + locked.id()
                        + " was not refunded: " + step.decision());
            }
            LOGGER.info("Refund {} of case {} (order {}) succeeded on attempt {}: {} {}, provider reference {}",
                    locked.id(), locked.caseId(), locked.orderId(), locked.attempts(), locked.amount(),
                    locked.currency(), succeeded.providerReference());
            return SUCCEEDED;
        }
        boolean lookup = locked.reconciliationAttempts() != null;
        boolean absent = lookup && result instanceof RefundGatewayResult.NotFound;
        boolean rejected = !lookup && result instanceof RefundGatewayResult.RetryableFailure;
        if ((absent || rejected) && decide(status, RefundTrigger.RETRY_LATER, locked, now)
                instanceof Decision.Apply<RefundStatus, RefundTrigger>) {
            // The wait before the lookup already counted as the first backoff. A new submission takes a fresh claim
            // and version, so a worker that lost the lease cannot issue it.
            LocalDateTime next = now.plus(backoff(locked.attempts()))
                    .minus(absent ? settings.retryBackoff() : Duration.ZERO);
            refundRepository.save(moved(locked, RefundStatus.PENDING, locked.attempts(), next, null, null,
                    truncate(failure(result)), null, now));
            return RETRIED;
        }
        if (!(result instanceof RefundGatewayResult.PermanentFailure) && !rejected) {
            int lookups = Objects.requireNonNullElse(locked.reconciliationAttempts(), 0);
            if (lookups < settings.maxReconciliationAttempts()) {
                requireApplied(decide(status, RefundTrigger.DEFER_RECONCILIATION, locked, now), locked);
                LocalDateTime next = now.plus(backoff(lookups + 1));
                refundRepository.save(moved(locked, RefundStatus.PENDING, locked.attempts(), next, null, null,
                        truncate(failure(result)), null, now, lookups));
                LOGGER.warn("Refund {} needs reconciliation after submission {} and {} lookup(s), next lookup at {}",
                        locked.id(), locked.attempts(), lookups, next);
                return RETRIED;
            }
            giveUp(locked, status, "Unknown outcome after " + lookups + " lookups. Check the gateway manually: "
                    + failure(result), locked.attempts(), now);
            return FAILED;
        }
        giveUp(locked, status, failure(result), locked.attempts(), now);
        return FAILED;
    }


    /**
     * GIVE_UP: the refund, PROCESSING in {@code from}, becomes FAILED with {@code error}, for an admin to retry; its
     * case stays in REFUNDING.
     *
     * @param from     the refund's status as the step finds it: PROCESSING, after this claim or an earlier one
     * @param attempts the attempts made, this claim's included
     */
    private void giveUp(RefundEntity processing, RefundStatus from, String error, int attempts, LocalDateTime now) {
        requireApplied(decide(from, RefundTrigger.GIVE_UP, processing, now), processing);
        refundRepository.save(moved(processing, RefundStatus.FAILED, attempts, null, null, null, truncate(error), null,
                now));
        LOGGER.error("Refund {} of case {} (order {}, {} {}) gave up after {} attempt(s): {}", processing.id(),
                processing.caseId(), processing.orderId(), processing.amount(), processing.currency(), attempts, error);
    }


    private Decision<RefundStatus, RefundTrigger> decide(
            RefundStatus status,
            RefundTrigger trigger,
            RefundEntity current,
            LocalDateTime now
    ) {
        return RefundStateMachine.DEFINITION.decide(status, trigger, AfterSalesActor.SYSTEM,
                new RefundTransitionContext(current, now, settings.maxAttempts()));
    }


    /**
     * The backoff after the failure of attempt {@code attempts}: retry-backoff x 2^(attempts - 1), at most
     * retry-backoff-max.
     */
    Duration backoff(int attempts) {
        Duration backoff = settings.retryBackoff();
        for (int made = 1; made < attempts && backoff.compareTo(settings.retryBackoffMax()) < 0; made++) {
            backoff = backoff.multipliedBy(2);
        }
        return backoff.compareTo(settings.retryBackoffMax()) < 0 ? backoff : settings.retryBackoffMax();
    }


    static void requireApplied(Decision<RefundStatus, RefundTrigger> decision, RefundEntity refund) {
        if (!(decision instanceof Decision.Apply<RefundStatus, RefundTrigger>)) {
            throw new IllegalStateException("Refund " + refund.id() + " in " + refund.status() + ": " + decision);
        }
    }


    private static String failure(RefundGatewayResult result) {
        if (result instanceof RefundGatewayResult.RetryableFailure retryable) {
            return retryable.error();
        }
        if (result instanceof RefundGatewayResult.Unknown unknown) {
            return unknown.error();
        }
        if (result instanceof RefundGatewayResult.NotFound) {
            return "No credit found for this gateway key";
        }
        return ((RefundGatewayResult.PermanentFailure) result).error();
    }


    static String truncate(String error) {
        return error.length() <= MAX_ERROR_LENGTH ? error : error.substring(0, MAX_ERROR_LENGTH);
    }


    /**
     * The refund after a step at {@code now}: a PENDING refund has its next attempt, a PROCESSING one its lease, and
     * neither is kept in another status. Its failed claims start over.
     */
    private static RefundEntity moved(
            RefundEntity current,
            RefundStatus status,
            int attempts,
            LocalDateTime nextAttemptAt,
            LocalDateTime claimedUntil,
            String providerReference,
            String lastError,
            LocalDateTime succeededAt,
            LocalDateTime now
    ) {
        return moved(current, status, attempts, nextAttemptAt, claimedUntil, providerReference, lastError, succeededAt,
                now, null);
    }


    private static RefundEntity moved(
            RefundEntity current,
            RefundStatus status,
            int attempts,
            LocalDateTime nextAttemptAt,
            LocalDateTime claimedUntil,
            String providerReference,
            String lastError,
            LocalDateTime succeededAt,
            LocalDateTime now,
            Integer reconciliationAttempts
    ) {
        return new RefundEntity(
                current.id(),
                current.caseId(),
                current.orderId(),
                current.customerId(),
                current.gatewayKey(),
                current.paymentReference(),
                current.amount(),
                current.currency(),
                status.name(),
                attempts,
                nextAttemptAt,
                claimedUntil,
                providerReference,
                lastError,
                current.version(),
                current.createdAt(),
                now,
                succeededAt,
                0,
                reconciliationAttempts
        );
    }


    /**
     * The executor's settings (app.after-sales.refund.*, app.after-sales.refund-gateway.timeout and max-threads, and
     * the poller's batch size), checked at startup.
     *
     * @param batchSize        refunds handled per run at most; at least 1
     * @param maxAttempts      submission attempts before only lookups are allowed
     * @param retryBackoff     the wait after the first failed attempt; it doubles with every further one. Also the
     *                         wait after a claim that failed before its call
     * @param retryBackoffMax  the longest wait between attempts
     * @param claimTimeout     the lease of a claim: after it another executor may reclaim the refund
     * @param gatewayTimeout   how long a gateway call is waited for; shorter than the lease (section 19.10)
     * @param gatewayThreads   the most gateway calls running at once, calls that outlived their timeout included; at
     *                         least 1
     * @param maxClaimFailures the claims of a refund that may fail in a row after the claim, before any call, until
     *                         the last one gives the refund up; at least 1
     * @param maxReconciliationAttempts lookup claims allowed per unknown outcome, independent of submissions
     */
    record Settings(
            int batchSize,
            int maxAttempts,
            Duration retryBackoff,
            Duration retryBackoffMax,
            Duration claimTimeout,
            Duration gatewayTimeout,
            int gatewayThreads,
            int maxClaimFailures,
            int maxReconciliationAttempts
    ) {

        /**
         * The default app.after-sales.refund.max-claim-failures.
         */
        static final int DEFAULT_MAX_CLAIM_FAILURES = 10;

        Settings {
            batchSize = Math.max(1, batchSize);
            if (maxAttempts < 1) {
                throw new IllegalArgumentException(
                        "app.after-sales.refund.max-attempts must be at least 1, got " + maxAttempts);
            }
            if (gatewayThreads < 1) {
                throw new IllegalArgumentException(
                        "app.after-sales.refund-gateway.max-threads must be at least 1, got " + gatewayThreads);
            }
            if (maxReconciliationAttempts < 1) {
                throw new IllegalArgumentException("app.after-sales.refund.max-reconciliation-attempts must be at least 1");
            }
            if (maxClaimFailures < 1) {
                throw new IllegalArgumentException(
                        "app.after-sales.refund.max-claim-failures must be at least 1, got " + maxClaimFailures);
            }
            requirePositive(retryBackoff, "app.after-sales.refund.retry-backoff");
            requirePositive(retryBackoffMax, "app.after-sales.refund.retry-backoff-max");
            requirePositive(claimTimeout, "app.after-sales.refund.claim-timeout");
            requirePositive(gatewayTimeout, "app.after-sales.refund-gateway.timeout");
            if (retryBackoffMax.compareTo(retryBackoff) < 0) {
                throw new IllegalArgumentException("app.after-sales.refund.retry-backoff-max (" + retryBackoffMax
                        + ") must not be shorter than app.after-sales.refund.retry-backoff (" + retryBackoff + ")");
            }
            if (gatewayTimeout.compareTo(claimTimeout) >= 0) {
                // The lease would end while the call may still succeed, and another executor would call again.
                throw new IllegalArgumentException("app.after-sales.refund-gateway.timeout (" + gatewayTimeout
                        + ") must be shorter than app.after-sales.refund.claim-timeout (" + claimTimeout + ")");
            }
        }


        Settings(
                int batchSize,
                int maxAttempts,
                Duration retryBackoff,
                Duration retryBackoffMax,
                Duration claimTimeout,
                Duration gatewayTimeout,
                int gatewayThreads
        ) {
            this(batchSize, maxAttempts, retryBackoff, retryBackoffMax, claimTimeout, gatewayTimeout, gatewayThreads,
                    DEFAULT_MAX_CLAIM_FAILURES, 8);
        }


        private static void requirePositive(Duration duration, String property) {
            if (duration == null || duration.isNegative() || duration.isZero()) {
                throw new IllegalArgumentException(property + " must be positive, got " + duration);
            }
        }
    }


    /**
     * What the claim transaction left to do.
     *
     * @param refund  the claimed refund, PROCESSING with its lease, to call the gateway for; null when the claim
     *                transaction finished the refund
     * @param outcome the metric outcome of a refund the claim transaction finished (given up or skipped); null when
     *                there is a call to make
     */
    private record Claim(RefundEntity refund, String outcome) {
    }


    /**
     * What a run does after one claim.
     */
    private enum Next {
        /**
         * Nothing was due: the run ends without a refund handled.
         */
        NONE_DUE,
        /**
         * A refund was handled; the run goes on.
         */
        GO_ON,
        /**
         * A refund was handled and the run ends (skipped, or interrupted while waiting for the gateway).
         */
        END_RUN
    }
}
