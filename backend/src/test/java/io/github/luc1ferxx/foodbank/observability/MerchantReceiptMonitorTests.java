package io.github.luc1ferxx.foodbank.observability;


import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;


import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;


class MerchantReceiptMonitorTests {

    @Test
    void incompleteRowsRemainOutstandingAndAnUnsuccessfulReadCannotReportRecovery() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        var now = LocalDateTime.of(2026, 2, 5, 1, 0);
        jdbc.execute("CREATE TABLE order_payments(order_id bigint, captured_at timestamp)");
        jdbc.execute("CREATE TABLE merchant_orders(order_id bigint, paid_at timestamp)");
        jdbc.update("INSERT INTO order_payments VALUES(1,?), (2,?), (3,?), (4,?)",
                now.minusSeconds(60), now.minusMinutes(15), now.minusMinutes(16), now.minusSeconds(61));
        jdbc.update("INSERT INTO merchant_orders VALUES(2,null), (4,?)", now);
        var registry = new SimpleMeterRegistry();
        try {
            var monitor = new MerchantReceiptMonitor(jdbc, registry);
            var missing = registry.get(MerchantReceiptMonitor.MISSING).gauge();
            var lastSuccess = registry.get(MerchantReceiptMonitor.LAST_SUCCESS).gauge();
            Assertions.assertTrue(Double.isNaN(missing.value()));
            monitor.sample(now);
            Assertions.assertEquals(1, missing.value());
            jdbc.execute("UPDATE merchant_orders SET paid_at = CURRENT_TIMESTAMP WHERE order_id = 2");
            monitor.sample(now);
            Assertions.assertEquals(0, missing.value());
            monitor.sample(now.plusSeconds(1));
            Assertions.assertEquals(1, missing.value());
            jdbc.execute("DROP ALL OBJECTS");
            Assertions.assertThrows(DataAccessException.class, () -> monitor.sample(now.plusSeconds(30)));
            Assertions.assertEquals(now.plusSeconds(1).toEpochSecond(ZoneOffset.UTC), lastSuccess.value());
            Assertions.assertEquals(1, missing.value());
        } finally {
            registry.close();
        }
    }


    @Test
    void theTimerObservesOnlyValidDelays() {
        var now = LocalDateTime.of(2026, 2, 5, 1, 0);
        var registry = new SimpleMeterRegistry();
        try {
            var metrics = new ApplicationMetricsService(registry);
            metrics.recordMerchantInboxDelay(now, now.plusSeconds(4));
            metrics.recordMerchantInboxDelay(now, now.minusSeconds(1));
            var timer = registry.get("onlineorder.fulfilment.merchant.inbox.delay").timer();
            Assertions.assertEquals(1, timer.count());
            Assertions.assertEquals(4, timer.totalTime(TimeUnit.SECONDS));
        } finally {
            registry.close();
        }
    }
}
