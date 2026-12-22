package io.github.luc1ferxx.foodbank.aftersales;


import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.ActiveProfiles;


/**
 * The automatic refund of a cancelled paid order on H2 (the {@code h2} profile): the customer's cancel opens the same
 * case, refund and event as on PostgreSQL, synchronously and without Kafka (ADR 0002 D12), and the orders without a
 * refund cancel as before.
 */
@SpringBootTest(properties = {
        // Sessions live in the MockMvc session instead of Redis.
        "spring.autoconfigure.exclude=" +
                "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration"
})
@AutoConfigureMockMvc
@ActiveProfiles("h2")
class CancellationRefundH2IntegrationTests extends AbstractCancellationRefundIntegrationTests {
}
