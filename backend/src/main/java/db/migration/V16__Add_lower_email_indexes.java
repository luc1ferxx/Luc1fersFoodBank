package db.migration;


import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;


/**
 * Adds the indexes behind the case-insensitive login lookups on PostgreSQL.
 *
 * <p>A login reads its account and its authorities with {@code WHERE LOWER(email) = LOWER(?)} (AppConfig) and records
 * the attempt with the same condition (CustomerRepository), as does the email check of staff provisioning. The UNIQUE
 * constraint on customers.email cannot serve {@code LOWER(email)}, and authorities had no index on email at all, so
 * every login scanned customers twice and authorities once. These are plain indexes: the migration adds no constraint
 * that existing rows could fail.
 *
 * <p>A Java migration because H2, which backs the {@code h2} profile, cannot index an expression: on anything but
 * PostgreSQL it only records its version (H2 is for local runs; its lookups scan). Like V3, each plain CREATE INDEX runs
 * inside Flyway's transaction, so writes to its table (signups, staff provisioning, the update every login makes) wait
 * until the migration commits: 0.8 s per index for a million rows, measured on PostgreSQL 16. CREATE INDEX
 * CONCURRENTLY would let them through, but it waits for every open transaction, Flyway's own one for its transactional
 * advisory lock included, so the build would never finish (V3 has the details).
 */
public class V16__Add_lower_email_indexes extends BaseJavaMigration {

    static final String CUSTOMERS_INDEX = "idx_customers_lower_email";

    static final String AUTHORITIES_INDEX = "idx_authorities_lower_email";

    private static final Logger LOGGER = LoggerFactory.getLogger(V16__Add_lower_email_indexes.class);


    @Override
    public void migrate(Context context) throws SQLException {
        Connection connection = context.getConnection();
        if (!"PostgreSQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) {
            LOGGER.info(
                    "Skipping {}: expression indexes are only created on PostgreSQL",
                    V16__Add_lower_email_indexes.class.getSimpleName()
            );
            return;
        }

        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE INDEX " + CUSTOMERS_INDEX + " ON customers (LOWER(email))");
            statement.execute("CREATE INDEX " + AUTHORITIES_INDEX + " ON authorities (LOWER(email))");
        }
    }
}
