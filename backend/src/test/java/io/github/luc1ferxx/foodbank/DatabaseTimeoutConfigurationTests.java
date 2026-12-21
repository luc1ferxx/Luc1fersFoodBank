package io.github.luc1ferxx.foodbank;


import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;


import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;


@Testcontainers(disabledWithoutDocker = true)
class DatabaseTimeoutConfigurationTests {

    @Container
    static PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("onlineorder")
            .withUsername("postgres")
            .withPassword("secret");

    private final ApplicationContextRunner contextRunner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class, FlywayAutoConfiguration.class));


    @Test
    void everyPooledConnection_shouldCarryTheConfiguredTimeouts() {
        postgresContext().run(context -> {
            HikariDataSource dataSource = context.getBean(HikariDataSource.class);

            // Flyway already ran the schema migrations and the demo seed against the same database.
            Assertions.assertTrue(new JdbcTemplate(dataSource).queryForObject("SELECT COUNT(*) FROM restaurants", Integer.class) > 0);

            List<Connection> connections = new ArrayList<>();
            try {
                for (int i = 0; i < 5; i++) {
                    connections.add(dataSource.getConnection());
                }
                for (Connection connection : connections) {
                    Assertions.assertEquals("10s", show(connection, "statement_timeout"));
                    Assertions.assertEquals("3s", show(connection, "lock_timeout"));
                    Assertions.assertEquals("1min", show(connection, "idle_in_transaction_session_timeout"));
                    // The server's keepalive probes (seconds): a client gone without closing frees its slot in 2 minutes.
                    Assertions.assertEquals("60", show(connection, "tcp_keepalives_idle"));
                    Assertions.assertEquals("10", show(connection, "tcp_keepalives_interval"));
                    Assertions.assertEquals("6", show(connection, "tcp_keepalives_count"));
                    // Milliseconds; ends a session whose sent data stays unacknowledged, which keepalives do not probe.
                    Assertions.assertEquals("120000", show(connection, "tcp_user_timeout"));
                    // The driver's socketTimeout: a primary that stops answering holds a connection 15 s at most.
                    Assertions.assertEquals(15_000, connection.getNetworkTimeout());
                }
            } finally {
                for (Connection connection : connections) {
                    connection.close();
                }
            }
        });
    }


    @Test
    void flywayConnections_shouldNotCarryTheRequestTimeouts() {
        postgresContext().run(context -> {
            DataSource migrationDataSource = context.getBean(Flyway.class).getConfiguration().getDataSource();

            Assertions.assertNotSame(context.getBean(HikariDataSource.class), migrationDataSource);
            // SET LOCAL cannot raise the timeout for a non-transactional migration such as
            // CREATE INDEX CONCURRENTLY, so migrations must not start with the request timeouts.
            try (Connection connection = migrationDataSource.getConnection()) {
                Assertions.assertEquals("0", show(connection, "statement_timeout"));
                Assertions.assertEquals("0", show(connection, "lock_timeout"));
                Assertions.assertEquals("0", show(connection, "idle_in_transaction_session_timeout"));
                Assertions.assertEquals("0", show(connection, "tcp_user_timeout"));
                // Nor the pool's socket timeout, which would cut a migration that runs longer.
                Assertions.assertEquals(0, connection.getNetworkTimeout());
            }
        });
    }


    @Test
    void statementTimeout_shouldCancelLongRunningStatements() {
        postgresContext()
                .withPropertyValues("FLYWAY_ENABLED=false", "DATABASE_STATEMENT_TIMEOUT_MS=200")
                .run(context -> {
                    HikariDataSource dataSource = context.getBean(HikariDataSource.class);

                    try (Connection connection = dataSource.getConnection();
                         Statement statement = connection.createStatement()) {
                        SQLException ex = Assertions.assertThrows(
                                SQLException.class,
                                () -> statement.execute("SELECT pg_sleep(5)")
                        );
                        Assertions.assertEquals("57014", ex.getSQLState());
                    }
                });
    }


    @Test
    void lockTimeout_shouldFailInsteadOfWaitingForALockedTable() {
        postgresContext()
                .withPropertyValues("FLYWAY_ENABLED=false", "DATABASE_LOCK_TIMEOUT_MS=200")
                .run(context -> {
                    HikariDataSource dataSource = context.getBean(HikariDataSource.class);
                    new JdbcTemplate(dataSource).execute("CREATE TABLE IF NOT EXISTS lock_timeout_probe (id INT)");

                    try (Connection lockHolder = dataSource.getConnection();
                         Connection waiter = dataSource.getConnection()) {
                        lockHolder.setAutoCommit(false);
                        try (Statement statement = lockHolder.createStatement()) {
                            statement.execute("LOCK TABLE lock_timeout_probe IN ACCESS EXCLUSIVE MODE");
                        }

                        try (Statement statement = waiter.createStatement()) {
                            SQLException ex = Assertions.assertThrows(
                                    SQLException.class,
                                    () -> statement.executeQuery("SELECT COUNT(*) FROM lock_timeout_probe")
                            );
                            Assertions.assertEquals("55P03", ex.getSQLState());
                        } finally {
                            lockHolder.rollback();
                        }
                    }
                });
    }


    /**
     * A client that vanished mid-transaction (its node lost) sends nothing more. The server ends such a transaction
     * after the idle timeout, so its row is free again, and the pool replaces the ended connection.
     */
    @Test
    void idleInTransactionTimeout_shouldEndAnAbandonedTransactionAndFreeItsRowLocks() {
        postgresContext()
                .withPropertyValues("DATABASE_IDLE_IN_TRANSACTION_TIMEOUT_MS=500", "DATABASE_POOL_MAX_SIZE=2")
                .run(context -> {
                    HikariDataSource dataSource = context.getBean(HikariDataSource.class);
                    Long restaurantId = new JdbcTemplate(dataSource)
                            .queryForObject("SELECT MIN(id) FROM restaurants", Long.class);
                    String lockRow = "SELECT id FROM restaurants WHERE id = " + restaurantId + " FOR UPDATE";

                    try (Connection abandoned = dataSource.getConnection()) {
                        abandoned.setAutoCommit(false);
                        try (Statement statement = abandoned.createStatement()) {
                            statement.execute(lockRow);
                        }

                        awaitRowFree(dataSource, lockRow + " NOWAIT");
                        SQLException ended = Assertions.assertThrows(SQLException.class, abandoned::commit);
                        // 25P03 when the driver still reads the server's last message, else a closed connection.
                        String state = String.valueOf(ended.getSQLState());
                        Assertions.assertTrue(state.equals("25P03") || state.startsWith("08"), ended.toString());
                    }
                    // Both connections of the pool answer, the ended one replaced.
                    try (Connection first = dataSource.getConnection();
                         Connection second = dataSource.getConnection()) {
                        Assertions.assertEquals("500ms", show(first, "idle_in_transaction_session_timeout"));
                        Assertions.assertEquals("500ms", show(second, "idle_in_transaction_session_timeout"));
                    }
                });
    }


    /**
     * Runs {@code lockNoWait} until it gets the row, at most 5 s.
     */
    private static void awaitRowFree(DataSource dataSource, String lockNoWait) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (true) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute(lockNoWait);
                return;
            } catch (SQLException ex) {
                Assertions.assertEquals("55P03", ex.getSQLState(), ex.getMessage());
                Assertions.assertTrue(System.nanoTime() < deadline, "the abandoned transaction still holds the row");
                Thread.sleep(50);
            }
        }
    }


    private ApplicationContextRunner postgresContext() {
        // Overriding DATABASE_URL must keep the timeouts, so they are not part of the JDBC URL.
        return contextRunner.withPropertyValues(
                "DATABASE_URL=" + POSTGRES.getJdbcUrl(),
                "DATABASE_USERNAME=" + POSTGRES.getUsername(),
                "DATABASE_PASSWORD=" + POSTGRES.getPassword(),
                "FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo"
        );
    }


    private static String show(Connection connection, String setting) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SHOW " + setting)) {
            Assertions.assertTrue(resultSet.next());
            return resultSet.getString(1);
        }
    }
}
