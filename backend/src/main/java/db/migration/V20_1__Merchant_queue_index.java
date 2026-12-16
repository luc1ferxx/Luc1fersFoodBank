package db.migration;


import org.flywaydb.core.api.migration.BaseJavaMigration;
import org.flywaydb.core.api.migration.Context;


import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;


/**
 * PostgreSQL can seek directly into the live PAID queue. H2 supports the same
 * keyset query but not the partial expression index. As in V16 the index builds
 * inside Flyway's transaction and holds up writes until the migration commits.
 */
public class V20_1__Merchant_queue_index extends BaseJavaMigration {

    @Override
    public void migrate(Context context) throws SQLException {
        Connection connection = context.getConnection();
        if (!"PostgreSQL".equalsIgnoreCase(connection.getMetaData().getDatabaseProductName())) {
            return;
        }
        try (Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE INDEX IF NOT EXISTS idx_merchant_orders_accept_queue
                    ON merchant_orders (restaurant_id, (accept_by IS NULL), (COALESCE(accept_by, created_at)), id)
                    WHERE status = 'PAID' AND paid_at IS NOT NULL
                    """);
        }
    }
}
