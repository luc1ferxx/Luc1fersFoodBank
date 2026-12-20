package io.github.luc1ferxx.foodbank.observability;


import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;


import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;


/**
 * A stopped consumer produces no latency samples. Check the primary independently of the Kafka pipeline.
 * The scan is bounded by the capture-time index, runs outside a checkout and never runs on a metrics scrape.
 * These are database-wide gauges: take the maximum across instances, never the sum.
 */
@Component
@ConditionalOnProperty(name = "app.kafka.enabled", havingValue = "true", matchIfMissing = true)
public final class MerchantReceiptMonitor {
    static final String MISSING = "onlineorder.fulfilment.merchant.receipts.overdue";
    static final String LAST_SUCCESS = "onlineorder.fulfilment.merchant.receipts.last.success.seconds";
    // Past a consumer group takeover (about 15 s; 47 s at the Kafka client's default session timeout) and the inbox
    // timer's largest bucket (30 s): stuck or lost, not slow.
    private static final Duration MISSING_AFTER = Duration.ofSeconds(60);

    private final JdbcTemplate jdbc;
    private volatile double missing = Double.NaN;
    private volatile long lastSuccess;


    public MerchantReceiptMonitor(JdbcTemplate jdbc, MeterRegistry registry) {
        this.jdbc = jdbc;
        registry.gauge(MISSING, this, monitor -> monitor.missing);
        registry.gauge(LAST_SUCCESS, this, monitor -> monitor.lastSuccess);
    }


    @Scheduled(fixedDelay = 30000, initialDelay = 10000)
    void refresh() {
        sample(LocalDateTime.now(ZoneOffset.UTC));
    }


    void sample(LocalDateTime now) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM order_payments p
                WHERE p.captured_at >= ? AND p.captured_at < ?
                  AND NOT EXISTS (SELECT 1 FROM merchant_orders m
                                  WHERE m.order_id = p.order_id AND m.paid_at IS NOT NULL)
                """, Long.class, now.minusMinutes(15), now.minus(MISSING_AFTER));
        if (count != null) {
            missing = count;
            lastSuccess = now.toEpochSecond(ZoneOffset.UTC);
        }
    }
}
