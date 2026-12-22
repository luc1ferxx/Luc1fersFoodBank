package io.github.luc1ferxx.foodbank.fulfilment.merchant;


import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;


/**
 * The merchant's side of after-sales on H2 (the {@code h2} profile): the same migrations, the H2 upserts and the same
 * answers as on PostgreSQL. The context is closed after the class, so it does not stay in the context cache.
 */
@SpringBootTest(properties = {
        // Sessions live in the MockMvc session instead of Redis.
        "spring.autoconfigure.exclude=" +
                "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration"
})
@AutoConfigureMockMvc
@ActiveProfiles("h2")
@DirtiesContext
class MerchantAfterSalesH2IntegrationTests extends AbstractMerchantAfterSalesIntegrationTests {
}
