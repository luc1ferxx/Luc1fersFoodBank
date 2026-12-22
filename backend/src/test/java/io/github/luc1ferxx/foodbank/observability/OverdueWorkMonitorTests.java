package io.github.luc1ferxx.foodbank.observability;


import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;


import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;


/**
 * On the migrated schema: a failed read only logs, so a renamed column would otherwise leave the alert silent.
 */
@ExtendWith(OutputCaptureExtension.class)
class OverdueWorkMonitorTests {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 2, 5, 1, 0);

    /**
     * An insert for each time the monitor reads, with the due time as its parameter.
     */
    private static final List<String> OPEN_WORK = List.of(
            """
            INSERT INTO refunds (case_id, order_id, customer_id, gateway_key, payment_reference, amount, currency,
                                 status, next_attempt_at, version, created_at, updated_at)
            VALUES (1, 1, 1, 'after-sales-case:1', 'SIMPAY-1', 5, 'USD', 'PENDING', ?, 0, now(), now())
            """,
            """
            INSERT INTO refunds (case_id, order_id, customer_id, gateway_key, payment_reference, amount, currency,
                                 status, claimed_until, version, created_at, updated_at)
            VALUES (2, 2, 1, 'after-sales-case:2', 'SIMPAY-2', 5, 'USD', 'PROCESSING', ?, 0, now(), now())
            """,
            """
            INSERT INTO after_sales_cases (order_id, customer_id, restaurant_id, kind, attempt_no, status, reason_code,
                                           description, order_total, requested_amount, currency, deadline_at, version,
                                           created_at, updated_at)
            VALUES (3, 1, 1, 'CUSTOMER_REQUEST', 1, 'PENDING_MERCHANT', 'MISSING_ITEM', 'No fries', 20, 5, 'USD', ?, 0,
                    now(), now())
            """,
            """
            INSERT INTO order_deadlines (order_id, deadline_type, due_at, created_at, updated_at)
            VALUES (4, 'ACCEPT', ?, now(), now())
            """
    );

    private final JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID()
            + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", ""));
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final OverdueWorkMonitor monitor = new OverdueWorkMonitor(jdbc, registry);


    @BeforeEach
    void migrate() {
        Flyway.configure().dataSource(jdbc.getDataSource()).locations("classpath:db/migration").load().migrate();
        // The rows stand alone, without the orders and the cases they would belong to.
        jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
    }


    @Test
    void eachSourcePastDue_shouldSetTheAgeWhenItIsTheOldest() {
        int seconds = 0;
        for (String insert : OPEN_WORK) {
            seconds += 90;
            jdbc.update(insert, NOW.minusSeconds(seconds));

            monitor.sample(NOW);

            Assertions.assertEquals(seconds, oldestOverdueAge(), insert);
        }
    }


    @Test
    void nothingPastDue_shouldReadZero() {
        monitor.sample(NOW);
        Assertions.assertEquals(0, oldestOverdueAge(), "no open work");

        OPEN_WORK.forEach(insert -> jdbc.update(insert, NOW.plusSeconds(1)));
        monitor.sample(NOW);
        Assertions.assertEquals(0, oldestOverdueAge(), "every due time is still ahead");
    }


    @Test
    void beforeTheFirstReadAndAfterAFailedOne_shouldReadNaN(CapturedOutput output) {
        Assertions.assertEquals(Double.NaN, oldestOverdueAge());
        monitor.sample(NOW);
        Assertions.assertEquals(0, oldestOverdueAge());

        jdbc.execute("DROP ALL OBJECTS");
        monitor.sample(NOW);

        Assertions.assertEquals(Double.NaN, oldestOverdueAge());
        Assertions.assertTrue(output.getOut().contains("Could not read the oldest overdue refund or deadline, its "
                + "gauge reads NaN until a read succeeds: org.springframework.jdbc.BadSqlGrammarException"),
                output::getOut);
    }


    private double oldestOverdueAge() {
        return registry.get(OverdueWorkMonitor.OLDEST_OVERDUE_AGE).timeGauge().value(TimeUnit.SECONDS);
    }
}
