package io.github.luc1ferxx.foodbank.aftersales;


import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;


/**
 * The admin's after-sales API on H2 (the {@code h2} profile): the same migrations, outbox sequence allocator, security
 * matchers and answers as on PostgreSQL.
 */
@SpringBootTest(properties = {
        // Sessions live in the MockMvc session instead of Redis.
        "spring.autoconfigure.exclude=" +
                "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration"
})
@AutoConfigureMockMvc
@ActiveProfiles("h2")
class AfterSalesAdminH2IntegrationTests extends AbstractAfterSalesAdminIntegrationTests {
}
