package io.github.luc1ferxx.foodbank;


import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;


import java.util.List;


@SpringBootTest
@ActiveProfiles("h2")
// The class moves the id sequences and leaves a single rider on duty, so no later class may get its database.
@DirtiesContext
class LargeIdH2IntegrationTests extends AbstractLargeIdIntegrationTests {

    @Override
    void restartIdAt(String table, long nextId) {
        jdbcTemplate.execute("ALTER TABLE " + table + " ALTER COLUMN id RESTART WITH " + nextId);
    }


    @Override
    List<String> narrowKeyGenerators() {
        return jdbcTemplate.queryForList("""
                SELECT LOWER(table_name)
                FROM information_schema.columns
                WHERE table_schema = CURRENT_SCHEMA
                  AND is_identity = 'YES'
                  AND (identity_maximum IS NULL OR identity_maximum < 9223372036854775807)
                ORDER BY 1
                """, String.class);
    }
}
