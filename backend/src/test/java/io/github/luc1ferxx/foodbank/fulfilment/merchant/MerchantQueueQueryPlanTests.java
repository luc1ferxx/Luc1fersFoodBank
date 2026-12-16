package io.github.luc1ferxx.foodbank.fulfilment.merchant;


import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;


import java.sql.Timestamp;
import java.util.Map;


/** The queue should seek into a large backlog, including after the boundary into orders without a deadline. */
@Testcontainers(disabledWithoutDocker = true)
class MerchantQueueQueryPlanTests {

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");


    @Test
    void firstAndDeepPages_shouldSeekWithoutSortingOrDiscardingAnEarlierPage() throws Exception {
        var dataSource = new DriverManagerDataSource(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        var jdbc = new NamedParameterJdbcTemplate(dataSource);
        jdbc.getJdbcTemplate().execute("""
                INSERT INTO merchant_orders (order_id, restaurant_id, customer_id, status, total_price, currency,
                                             items, paid_at, created_at, updated_at, accept_by)
                SELECT g, 1, 1, CASE WHEN g > 20000 THEN 'ACCEPTED' ELSE 'PAID' END, 1, 'USD', '[]', t, t, t,
                       CASE WHEN g <= 15000 THEN t + INTERVAL '10 minutes' END
                FROM generate_series(1, 30000) g
                CROSS JOIN LATERAL (SELECT TIMESTAMP '2026-10-01' + g * INTERVAL '1 second' AS t) s
                """);
        jdbc.getJdbcTemplate().execute("ANALYZE merchant_orders");
        String first = MerchantOrderRepository.class.getMethod("findQueueByRestaurantId", Long.class, int.class)
                .getAnnotation(Query.class).value();
        String next = MerchantOrderRepository.class.getMethod("findQueueAfter", Long.class, boolean.class,
                java.time.LocalDateTime.class, long.class, int.class).getAnnotation(Query.class).value();
        assertSeek(jdbc, first, Map.of("restaurantId", 1L, "limit", 51), 1);
        assertSeek(jdbc, next, Map.of("restaurantId", 1L, "limit", 51, "undated", false,
                "at", Timestamp.valueOf("2026-10-01 04:20:00"), "id", 15000L), 15001);
        assertSeek(jdbc, next, Map.of("restaurantId", 1L, "limit", 51, "undated", true,
                "at", Timestamp.valueOf("2026-10-01 05:00:00"), "id", 18000L), 18001);
    }


    private void assertSeek(NamedParameterJdbcTemplate jdbc, String sql, Map<String, ?> params, int firstId) {
        String plan = String.join("\n", jdbc.queryForList(
                "EXPLAIN (ANALYZE, BUFFERS, TIMING OFF) " + sql, params, String.class));
        Assertions.assertTrue(plan.contains("idx_merchant_orders_accept_queue"), plan);
        Assertions.assertFalse(plan.contains("Sort") || plan.contains("Seq Scan") || plan.contains("Rows Removed"), plan);
        var ids = jdbc.query(sql, params, (rs, row) -> rs.getInt("order_id"));
        Assertions.assertEquals(51, ids.size());
        Assertions.assertEquals(firstId, ids.getFirst());
    }
}
