package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.repository.OutboxEventRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.data.jdbc.repository.query.Query;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;


import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


/**
 * The hourly outbox cleanup (MaintenanceCleanupService) runs on every instance, each on its own schedule, so a run
 * finds only what expired since the previous run on any instance, often less than a batch. Its delete must read only
 * the expired rows, through idx_outbox_events_status_updated_id, instead of every published row, and delete exactly
 * the published rows past retention.
 */
@Testcontainers(disabledWithoutDocker = true)
class OutboxCleanupQueryPlanTests {

    private static final String INDEX_NAME = "idx_outbox_events_status_updated_id";
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 6, 1, 12, 0);
    private static final LocalDateTime CUTOFF = NOW.minusDays(7);
    private static final int BATCH_SIZE = 5000;
    private static final Map<String, Object> PARAMETERS = Map.of(
            "status", "PUBLISHED", "publishedBefore", Timestamp.valueOf(CUTOFF), "batchSize", BATCH_SIZE);

    @Container
    static PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("onlineorder")
            .withUsername("postgres")
            .withPassword("secret");


    @Test
    void cleanupDelete_shouldReadOnlyTheExpiredRowsAndDeleteExactlyThePublishedRowsPastRetention() throws Exception {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        String query = OutboxEventRepository.class
                .getMethod("deleteByStatusAndPublishedAtBefore", String.class, LocalDateTime.class, int.class)
                .getAnnotation(Query.class)
                .value();
        // Spring sends each named parameter as one placeholder per occurrence, in order.
        List<Object> parameters = new ArrayList<>();
        Matcher name = Pattern.compile(":(\\w+)").matcher(query);
        while (name.find()) {
            parameters.add(PARAMETERS.get(name.group(1)));
        }
        String delete = name.replaceAll("?");

        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement statement = connection.createStatement()) {
            // One event published every 31 seconds up to NOW, 20,000 in all, as the publisher writes them: updated_at
            // and published_at alike. Seven days of them are kept; the oldest 490 are older than the cutoff.
            statement.execute("""
                    INSERT INTO outbox_events (aggregate_type, aggregate_id, event_id, topic, event_key, event_type,
                                               payload, status, attempts, created_at, updated_at, published_at)
                    SELECT 'ORDER', g, 'evt-' || g, 'order-events', CAST(g AS TEXT), 'order.paid', '{}',
                           'PUBLISHED', 1, t.at, t.at, t.at
                    FROM generate_series(1, 20000) g
                    CROSS JOIN LATERAL (SELECT TIMESTAMP '%s' - (20000 - g) * INTERVAL '31 seconds' AS at) t
                    """.formatted(Timestamp.valueOf(NOW)));
            // Unpublished events never go, however old; nor does a published row before its published_at expired.
            statement.execute("""
                    INSERT INTO outbox_events (aggregate_type, aggregate_id, event_id, topic, event_key, event_type,
                                               payload, status, attempts, created_at, updated_at, published_at)
                    VALUES ('ORDER', 30001, 'old-pending', 'order-events', '30001', 'order.paid', '{}', 'PENDING',
                            0, TIMESTAMP '%1$s', TIMESTAMP '%1$s', NULL),
                           ('ORDER', 30002, 'old-failed', 'order-events', '30002', 'order.paid', '{}', 'FAILED',
                            5, TIMESTAMP '%1$s', TIMESTAMP '%1$s', NULL),
                           ('ORDER', 30003, 'old-abandoned', 'order-events', '30003', 'order.paid', '{}', 'ABANDONED',
                            5, TIMESTAMP '%1$s', TIMESTAMP '%1$s', NULL),
                           ('ORDER', 30004, 'published-later', 'order-events', '30004', 'order.paid', '{}',
                            'PUBLISHED', 1, TIMESTAMP '%1$s', TIMESTAMP '%1$s', TIMESTAMP '%2$s')
                    """.formatted(Timestamp.valueOf(CUTOFF.minusDays(1)), Timestamp.valueOf(CUTOFF.plusDays(1))));
            statement.execute("ANALYZE outbox_events");

            String planText = explain(connection, delete, parameters);
            Assertions.assertFalse(planText.contains("Seq Scan"), planText);
            // An index scan or a bitmap scan of the range: either reads only the expired rows.
            Assertions.assertTrue(planText.contains(INDEX_NAME), planText);
            Assertions.assertTrue(planText.contains("Index Cond: ((status = 'PUBLISHED'::text) AND (updated_at < "),
                    "the delete should read only the expired range of " + INDEX_NAME + ":\n" + planText);

            List<Integer> batches = new ArrayList<>();
            int deleted;
            do {
                try (PreparedStatement batch = connection.prepareStatement(delete)) {
                    bind(batch, parameters);
                    deleted = batch.executeUpdate();
                }
                batches.add(deleted);
            } while (deleted == BATCH_SIZE);
            Assertions.assertEquals(List.of(490), batches);

            try (ResultSet rows = statement.executeQuery("""
                    SELECT COUNT(*) FILTER (WHERE status = 'PUBLISHED'),
                           MIN(published_at) FILTER (WHERE event_id LIKE 'evt-%'),
                           string_agg(event_id, ',' ORDER BY event_id) FILTER (WHERE event_id NOT LIKE 'evt-%')
                    FROM outbox_events
                    """)) {
                Assertions.assertTrue(rows.next());
                Assertions.assertEquals(20000 - 490 + 1, rows.getLong(1));
                Assertions.assertFalse(rows.getTimestamp(2).toLocalDateTime().isBefore(CUTOFF));
                Assertions.assertEquals("old-abandoned,old-failed,old-pending,published-later", rows.getString(3));
            }
        }
    }


    private static String explain(Connection connection, String delete, List<Object> parameters) throws SQLException {
        List<String> plan = new ArrayList<>();
        try (PreparedStatement explain = connection.prepareStatement("EXPLAIN " + delete)) {
            bind(explain, parameters);
            try (ResultSet result = explain.executeQuery()) {
                while (result.next()) {
                    plan.add(result.getString(1));
                }
            }
        }
        return String.join("\n", plan);
    }


    private static void bind(PreparedStatement statement, List<Object> parameters) throws SQLException {
        for (int i = 0; i < parameters.size(); i++) {
            statement.setObject(i + 1, parameters.get(i));
        }
    }
}
