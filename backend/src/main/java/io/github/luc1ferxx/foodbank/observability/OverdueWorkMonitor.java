package io.github.luc1ferxx.foodbank.observability;


import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.TimeGauge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;


import java.time.Duration;
import java.time.LocalDateTime;
import java.util.concurrent.TimeUnit;


/**
 * How long the oldest due refund, after-sales deadline or order deadline has waited for its poller. A poller that is
 * switched off or stuck counts nothing, so the primary is read here, whether or not the pollers or Kafka are on, and
 * never on a metrics scrape. This is a database-wide gauge: take the maximum across instances, never the sum.
 */
@Component
public final class OverdueWorkMonitor {

    static final String OLDEST_OVERDUE_AGE = "onlineorder.deadlines.oldest_overdue_age";

    private static final Logger LOGGER = LoggerFactory.getLogger(OverdueWorkMonitor.class);

    private final JdbcTemplate jdbc;
    /** NaN before the first read and after a failed one. */
    private volatile double oldestOverdueAgeSeconds = Double.NaN;


    public OverdueWorkMonitor(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        TimeGauge.builder(OLDEST_OVERDUE_AGE, () -> oldestOverdueAgeSeconds, TimeUnit.SECONDS)
                .description("How long the oldest due refund, after-sales deadline or order deadline has waited, 0 "
                        + "when none is past due")
                .register(registry);
    }


    @Scheduled(fixedDelay = 30000, initialDelay = 10000)
    void refresh() {
        sample(LocalDateTime.now());
    }


    /**
     * Only open work has a time here: a settled case has no deadline_at, and a fired order deadline no row. Each MIN
     * reads one end of an index.
     */
    void sample(LocalDateTime now) {
        try {
            LocalDateTime oldestDue = jdbc.queryForObject("""
                    SELECT MIN(due) FROM (
                        SELECT MIN(next_attempt_at) AS due FROM refunds WHERE status = 'PENDING'
                        UNION ALL SELECT MIN(claimed_until) FROM refunds WHERE status = 'PROCESSING'
                        UNION ALL SELECT MIN(deadline_at) FROM after_sales_cases
                        UNION ALL SELECT MIN(due_at) FROM order_deadlines
                    ) d
                    """, LocalDateTime.class);
            oldestOverdueAgeSeconds = oldestDue == null
                    ? 0.0
                    : Math.max(0L, Duration.between(oldestDue, now).toMillis()) / 1000.0;
        } catch (RuntimeException ex) {
            oldestOverdueAgeSeconds = Double.NaN;
            LOGGER.warn("Could not read the oldest overdue refund or deadline, its gauge reads NaN until a read "
                    + "succeeds: {}", ex.toString());
        }
    }
}
