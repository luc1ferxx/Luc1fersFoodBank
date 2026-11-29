package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.repository.CustomerRepository;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.data.jdbc.repository.query.Query;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;


import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;


/**
 * A login looks its account and its authorities up by LOWER(email) (AppConfig) and records the attempt the same way
 * (CustomerRepository): V16's expression indexes must serve those statements instead of scans of customers and
 * authorities. Sequential scans are switched off, so the planner takes an index whenever one applies, however small
 * the tables are.
 */
@Testcontainers(disabledWithoutDocker = true)
class LoginEmailIndexPostgresTests {

    private static final String CUSTOMERS_INDEX = "idx_customers_lower_email";

    private static final String AUTHORITIES_INDEX = "idx_authorities_lower_email";

    @Container
    static PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("onlineorder")
            .withUsername("postgres")
            .withPassword("secret");


    @Test
    void emailLookups_shouldUseTheLowerEmailIndexes() throws Exception {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .load()
                .migrate();
        // One connection, so that the SET below holds for every EXPLAIN.
        SingleConnectionDataSource dataSource = new SingleConnectionDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), true);
        try {
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            NamedParameterJdbcTemplate named = new NamedParameterJdbcTemplate(jdbc);
            jdbc.execute("SET enable_seqscan = off");
            String email = "Login.User@Example.com";
            LocalDateTime now = LocalDateTime.now();

            assertUses(CUSTOMERS_INDEX,
                    jdbc.queryForList("EXPLAIN " + AppConfig.USERS_BY_EMAIL_QUERY, String.class, email));
            assertUses(AUTHORITIES_INDEX,
                    jdbc.queryForList("EXPLAIN " + AppConfig.AUTHORITIES_BY_EMAIL_QUERY, String.class, email));
            assertUses(CUSTOMERS_INDEX, named.queryForList(
                    "EXPLAIN " + query("recordFailedLoginAttempt", String.class, LocalDateTime.class, int.class),
                    Map.of("email", email, "lockedUntil", now, "lockThreshold", 5),
                    String.class
            ));
            assertUses(CUSTOMERS_INDEX, named.queryForList(
                    "EXPLAIN " + query("recordSuccessfulLogin", String.class, LocalDateTime.class),
                    Map.of("email", email, "lastLoginAt", now),
                    String.class
            ));
            assertUses(CUSTOMERS_INDEX, named.queryForList(
                    "EXPLAIN " + query("countByEmailIgnoreCase", String.class),
                    Map.of("email", email),
                    String.class
            ));
        } finally {
            dataSource.destroy();
        }
    }


    private static String query(String method, Class<?>... parameterTypes) throws NoSuchMethodException {
        return CustomerRepository.class.getMethod(method, parameterTypes).getAnnotation(Query.class).value();
    }


    private static void assertUses(String index, List<String> plan) {
        String planText = String.join("\n", plan);
        Assertions.assertTrue(planText.contains(index), "the plan should use " + index + ":\n" + planText);
        Assertions.assertFalse(planText.contains("Seq Scan"), planText);
    }
}
