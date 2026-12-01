package io.github.luc1ferxx.foodbank.fulfilment.merchant;


import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import tools.jackson.databind.ObjectMapper;


import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;


import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


/**
 * The merchant's order inbox on H2 (the {@code h2} profile), through HTTP, with more orders waiting for an answer than
 * a page holds. The context is closed after the class, so it does not stay in the context cache.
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
class MerchantOrderInboxH2IntegrationTests {

    private static final String BURGER_KING_MERCHANT = "merchant.burgerking@example.com";

    /** The page the console asks for, and the controller's default. */
    private static final int PAGE = 50;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.cache.type", () -> "none");
        registry.add("app.kafka.enabled", () -> "false");
        registry.add("app.outbox.publisher-enabled", () -> "false");
        registry.add("app.cleanup.enabled", () -> "false");
        registry.add("app.security.rate-limit.enabled", () -> "false");
    }


    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private MerchantOrderRepository merchantOrderRepository;


    /**
     * 52 orders wait at one restaurant, received a second apart. The last one's order.paid reached the inbox late (a
     * replayed dead letter, say): it was paid before all the others and received after them, so its accept deadline is
     * the last. The PAID page holds the orders by receipt, the first received on top, and leaves out the two received
     * last. Newest paid first, the order of the other lists, leaves out the first received, the next one the accept
     * timeout cancels; oldest paid first would put the late one on top.
     */
    @Test
    void paidList_shouldKeepTheOldestReceivedOrdersWhenMoreWaitThanAPageHolds() throws Exception {
        Long restaurantId = jdbcTemplate.queryForObject("""
                SELECT merchant_accounts.restaurant_id
                FROM merchant_accounts
                JOIN customers ON customers.id = merchant_accounts.customer_id
                WHERE customers.email = ?
                """, Long.class, BURGER_KING_MERCHANT);
        LocalDateTime firstReceived = LocalDateTime.of(2026, 11, 30, 12, 0);
        int late = PAGE + 1;
        List<Long> byReceipt = new ArrayList<>();
        for (int i = 0; i <= late; i++) {
            long orderId = 900_000L + i;
            LocalDateTime receivedAt = firstReceived.plusSeconds(i);
            LocalDateTime paidAt = i == late ? firstReceived.minusHours(1) : receivedAt.minusMinutes(1);
            merchantOrderRepository.insertPaidOrderIfAbsent(
                    orderId, null, restaurantId, 1L, new BigDecimal("6.39"), "USD", "[]", paidAt, receivedAt);
            byReceipt.add(orderId);
        }
        MockHttpSession merchant = login();

        Assertions.assertEquals(
                byReceipt.subList(0, PAGE),
                orderIds(get("/merchant/orders").param("status", "PAID").session(merchant)));
        // The unfiltered list stays newest paid first, without the first received and the late one.
        List<Long> newestPaidFirst = new ArrayList<>(byReceipt.subList(1, late));
        Collections.reverse(newestPaidFirst);
        Assertions.assertEquals(newestPaidFirst, orderIds(get("/merchant/orders").session(merchant)));
    }


    private MockHttpSession login() throws Exception {
        return (MockHttpSession) mockMvc.perform(post("/login")
                        .param("username", BURGER_KING_MERCHANT)
                        .param("password", "merchant123"))
                .andExpect(status().isOk())
                .andReturn()
                .getRequest()
                .getSession(false);
    }


    private List<Long> orderIds(MockHttpServletRequestBuilder request) throws Exception {
        String body = mockMvc.perform(request)
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        List<Long> ids = new ArrayList<>();
        objectMapper.readTree(body).forEach(order -> ids.add(order.get("order_id").asLong()));
        return ids;
    }
}
