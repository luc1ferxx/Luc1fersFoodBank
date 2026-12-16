package io.github.luc1ferxx.foodbank.aftersales;


import io.github.luc1ferxx.foodbank.money.Money;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;


import java.time.LocalDateTime;
import java.util.Optional;


/**
 * An append-only simulation of the provider's credits. Only the simulated gateway uses this table. Its transactions
 * always use the primary and commit independently of the caller. A unique-key conflict rolls back the insert before
 * the winner's receipt is read in a fresh transaction (also on PostgreSQL).
 */
@Repository
class SimulatedRefundLedger {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;


    SimulatedRefundLedger(JdbcTemplate jdbc, PlatformTransactionManager manager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(manager);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }


    boolean credit(RefundGatewayRequest request, String reference) {
        try {
            transaction.executeWithoutResult(status -> jdbc.update("""
                    INSERT INTO simulated_refund_ledger
                        (gateway_key, order_id, payment_reference, amount, currency, provider_reference, credited_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    """, request.gatewayKey(), request.orderId(), request.paymentReference(), request.amount().amount(),
                    request.amount().currency().getCurrencyCode(), reference, LocalDateTime.now()));
            return true;
        } catch (DuplicateKeyException duplicate) {
            return false;
        }
    }


    Optional<Receipt> lookup(String gatewayKey) {
        return Optional.ofNullable(transaction.execute(status -> jdbc.query("""
                SELECT order_id, payment_reference, amount, currency, provider_reference
                FROM simulated_refund_ledger WHERE gateway_key = ?
                """, (rs, index) -> new Receipt(rs.getLong("order_id"), rs.getString("payment_reference"),
                Money.of(rs.getBigDecimal("amount"), rs.getString("currency")), rs.getString("provider_reference")),
                gatewayKey).stream().findFirst().orElse(null)));
    }


    record Receipt(Long orderId, String paymentReference, Money amount, String providerReference) {
    }
}
