package io.github.luc1ferxx.foodbank.aftersales;


import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;


import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;


/**
 * The refund gateway of this demo, standing in for a payment provider (ADR 0002 section 9), like the simulated capture
 * of a paid checkout ({@code SIMPAY-...}). It refunds every request at once with the reference
 * {@code SIMREF-} followed by the first 20 hexadecimal digits of the SHA-256 of the gateway key: the same reference for
 * every call with the same key. The unique ledger entry enforces idempotency, including concurrent calls.
 *
 * <p>For demos and tests, the first app.after-sales.refund-gateway.fail-first-attempts attempts of every refund
 * (default 0) fail with a retryable "simulated gateway timeout".
 */
@Component
public final class SimulatedRefundGateway implements RefundGateway {

    static final String REFERENCE_PREFIX = "SIMREF-";

    static final String SIMULATED_FAILURE = "simulated gateway timeout";

    private static final int REFERENCE_DIGITS = 20;

    private final SimulatedRefundLedger ledger;
    private final int failFirstAttempts;
    private final boolean loseFirstResponse;


    public SimulatedRefundGateway(
            SimulatedRefundLedger ledger,
            @Value("${app.after-sales.refund-gateway.fail-first-attempts:0}") int failFirstAttempts,
            @Value("${app.after-sales.refund-gateway.lose-first-response:false}") boolean loseFirstResponse
    ) {
        if (failFirstAttempts < 0) {
            throw new IllegalArgumentException("app.after-sales.refund-gateway.fail-first-attempts must not be "
                    + "negative, got " + failFirstAttempts);
        }
        this.ledger = ledger;
        this.failFirstAttempts = failFirstAttempts;
        this.loseFirstResponse = loseFirstResponse;
    }


    @Override
    public RefundGatewayResult refund(RefundGatewayRequest request) {
        if (request.attempt() <= failFirstAttempts) {
            RefundGatewayResult previous = lookup(request);
            return previous instanceof RefundGatewayResult.NotFound
                    ? new RefundGatewayResult.RetryableFailure(SIMULATED_FAILURE) : previous;
        }
        String reference = reference(request.gatewayKey());
        if (!ledger.credit(request, reference)) {
            RefundGatewayResult prior = lookup(request);
            return prior instanceof RefundGatewayResult.NotFound
                    ? new RefundGatewayResult.PermanentFailure("Payment or provider reference credited under another key")
                    : prior;
        }
        if (loseFirstResponse) {
            return new RefundGatewayResult.Unknown("Simulated response lost after credit");
        }
        return new RefundGatewayResult.Succeeded(reference);
    }


    @Override
    public RefundGatewayResult lookup(RefundGatewayRequest request) {
        Optional<SimulatedRefundLedger.Receipt> entry;
        try {
            entry = ledger.lookup(request.gatewayKey());
        } catch (IllegalArgumentException invalidAmountOrCurrency) {
            return new RefundGatewayResult.PermanentFailure(
                    "Gateway receipt mismatch. Check the amount and currency manually");
        }
        if (entry.isEmpty()) {
            return new RefundGatewayResult.NotFound();
        }
        SimulatedRefundLedger.Receipt receipt = entry.get();
        if (!request.orderId().equals(receipt.orderId())
                || !request.paymentReference().equals(receipt.paymentReference())
                || !request.amount().equals(receipt.amount())
                || !reference(request.gatewayKey()).equals(receipt.providerReference())) {
            return new RefundGatewayResult.PermanentFailure(
                    "Gateway receipt mismatch. Check order, payment, amount, currency and refund reference manually");
        }
        return new RefundGatewayResult.Succeeded(receipt.providerReference());
    }


    /**
     * The reference of the refund made for {@code gatewayKey}.
     */
    static String reference(String gatewayKey) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(gatewayKey.getBytes(StandardCharsets.UTF_8));
            return REFERENCE_PREFIX + HexFormat.of().formatHex(digest).substring(0, REFERENCE_DIGITS);
        } catch (NoSuchAlgorithmException ex) {
            // Every Java platform has SHA-256.
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }
}
