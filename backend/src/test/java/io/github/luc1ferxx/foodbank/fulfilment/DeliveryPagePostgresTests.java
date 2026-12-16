package io.github.luc1ferxx.foodbank.fulfilment;


import io.github.luc1ferxx.foodbank.fulfilment.dispatch.DeliveryDto;
import io.github.luc1ferxx.foodbank.fulfilment.dispatch.DispatchService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;


import java.util.List;


@SpringBootTest(properties = {"app.kafka.enabled=false", "app.outbox.publisher-enabled=false",
        "app.cleanup.enabled=false", "spring.cache.type=none"})
@Testcontainers(disabledWithoutDocker = true)
class DeliveryPagePostgresTests {
    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine")
            .withCommand("postgres", "-c", "shared_preload_libraries=pg_stat_statements")
            .withUsername("postgres");


    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
    }


    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private DispatchService dispatch;


    @Test
    void eachNonEmptyPage_readsRiderNamesOnceAcrossFiltersAndPageSizes() {
        jdbc.execute("CREATE EXTENSION IF NOT EXISTS pg_stat_statements");
        check(null, null, 100, 0);
        jdbc.update("INSERT INTO riders (id, name) SELECT i, 'Rider ' || i FROM generate_series(1, 100) AS i");
        jdbc.update("""
                INSERT INTO deliveries (id,order_id,customer_id,restaurant_id,rider_id,status,assigned_at,updated_at)
                SELECT i,i,1,1,i,'ASSIGNED',TIMESTAMP '2026-01-01 10:00:00',CURRENT_TIMESTAMP FROM generate_series(1, 100) AS i
                """);
        for (int size : List.of(1, 50, 100)) {
            List<DeliveryDto> page = check(null, null, size, size);
            for (int i = 0; i < size; i++) {
                Assertions.assertEquals(100L - i, page.get(i).orderId());
                Assertions.assertEquals("Rider " + (100 - i), page.get(i).riderName());
            }
        }
        Assertions.assertEquals("Rider 7", check(7L, null, 100, 1).getFirst().riderName());
        jdbc.update("UPDATE deliveries SET rider_id = 7");
        Assertions.assertTrue(check(null, 7L, 100, 100).stream().allMatch(row -> "Rider 7".equals(row.riderName())));
        check(null, 1L, 50, 0);
    }


    private List<DeliveryDto> check(Long orderId, Long riderId, int limit, int size) {
        long before = reads();
        var page = dispatch.getDeliveries(orderId, riderId, limit);
        long queries = reads() - before;
        System.out.printf("PROBE deliveries=%d order=%s rider=%s selects=%d%n", size, orderId, riderId, queries);
        Assertions.assertEquals(size, page.size());
        Assertions.assertEquals(size == 0 ? 1 : 2, queries);
        return page;
    }


    private long reads() {
        return jdbc.queryForObject("""
                SELECT coalesce(sum(calls),0) FROM pg_stat_statements
                WHERE query ILIKE 'SELECT %' AND query NOT ILIKE '%pg_stat_statements%'
                  AND (query ILIKE '%FROM %deliveries%' OR query ILIKE '%FROM %riders%')
                """, Long.class);
    }
}
