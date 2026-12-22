package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.service.CustomerService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;


import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


/**
 * The cart's HTTP contract, including atomic restaurant changes and legacy unconditional requests.
 */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=" +
                "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration"
})
@AutoConfigureMockMvc
@ActiveProfiles("h2")
class CartClearIntegrationTests {

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.cache.type", () -> "none");
        registry.add("app.kafka.enabled", () -> "false");
        registry.add("app.security.rate-limit.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CustomerService customerService;

    @Autowired
    private ObjectMapper mapper;


    @Test
    void cartId_shouldRoundTripThroughCheckoutBeyondJavaScriptIntegerPrecision() throws Exception {
        String email = "cart-bigint-" + System.nanoTime() + "@example.com";
        customerService.signUp(email, "demo123", "Cart", "Bigint");
        Long customerId = customerService.getCustomerByEmail(email).id();
        long largeId = 9007199254740993L;
        Assertions.assertEquals(1, jdbcTemplate.update(
                "UPDATE carts SET id = ? WHERE customer_id = ?", largeId, customerId));
        MockHttpSession customer = login(email, "demo123");
        mockMvc.perform(get("/cart").session(customer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(largeId))
                .andExpect(jsonPath("$.cart_id").value("9007199254740993"))
                .andExpect(jsonPath("$.cart_version").value(0));
        mockMvc.perform(post("/cart").session(customer).header("Idempotency-Key", "big-add")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                                {"menu_id":%d,"expected_cart_id":"%d","expected_cart_version":0}
                                """.formatted(menuItemOf("Burger King"), largeId)))
                .andExpect(status().isOk());
        String body = """
                {"cardholder_name":"Demo User","card_number":"4242424242424242","expiry":"12/30","cvv":"123",
                 "expected_cart_id":"%d","expected_cart_version":1}
                """;
        mockMvc.perform(post("/payments/checkout").session(customer).header("Idempotency-Key", "big-pay")
                        .contentType(MediaType.APPLICATION_JSON).content(body.formatted(largeId - 1)))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CART_CHANGED"));
        mockMvc.perform(post("/payments/checkout").session(customer).header("Idempotency-Key", "big-pay")
                        .contentType(MediaType.APPLICATION_JSON).content(body.formatted(largeId)))
                .andExpect(status().isOk()).andExpect(jsonPath("$.status").value("PAID"));
    }


    @Test
    void conditionalCartEdits_shouldBindTheExactIdAndRejectStaleMutations() throws Exception {
        MockHttpSession customer = signUpAndLogin();
        long burger = menuItemOf("Burger King");
        long tofu = menuItemOf("SGD Tofu House");
        String id = mapper.readTree(mockMvc.perform(get("/cart").session(customer))
                .andExpect(jsonPath("$.cart_id").isString()).andReturn().getResponse().getContentAsString())
                .get("cart_id").asString();
        String add = """
                {"menu_id":%d,"expected_cart_id":"%s","expected_cart_version":0}
                """.formatted(burger, id);
        mockMvc.perform(post("/cart").session(customer).contentType(MediaType.APPLICATION_JSON).content(add))
                .andExpect(status().isBadRequest());
        String cart = "";
        for (int i = 0; i < 2; i++) {
            cart = mockMvc.perform(post("/cart").session(customer).header("Idempotency-Key", "add")
                            .contentType(MediaType.APPLICATION_JSON).content(add))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.cart_id").value(id))
                    .andExpect(jsonPath("$.cart_version").value(1))
                    .andExpect(jsonPath("$.order_items[0].quantity").value(1))
                    .andReturn().getResponse().getContentAsString();
        }
        mockMvc.perform(get("/cart").session(customer)).andExpect(content().json(cart, JsonCompareMode.STRICT));
        String line = mapper.readTree(cart).get("order_items").get(0).get("order_item_id").asString();
        String putBody = """
                {"quantity":3,"expected_cart_id":"%s","expected_cart_version":1}
                """.formatted(id);
        mockMvc.perform(put("/cart/items/" + line).session(customer)
                        .contentType(MediaType.APPLICATION_JSON).content(putBody))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cart_version").value(2))
                .andExpect(jsonPath("$.order_items[0].quantity").value(3));
        mockMvc.perform(put("/cart/items/" + line).session(customer)
                        .contentType(MediaType.APPLICATION_JSON).content(putBody))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CART_CHANGED"));
        for (String path : new String[]{"/cart", "/cart/items/" + line}) {
            mockMvc.perform(delete(path).session(customer)
                            .param("expected_cart_id", id).param("expected_cart_version", "1"))
                    .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("CART_CHANGED"));
        }
        String replace = """
                {"menu_id":%d,"expected_cart_id":"%s","expected_cart_version":2,"replace_cart":true}
                """.formatted(tofu, id);
        String switched = mockMvc.perform(post("/cart").session(customer).header("Idempotency-Key", "switch")
                        .contentType(MediaType.APPLICATION_JSON).content(replace))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cart_version").value(3))
                .andExpect(jsonPath("$.order_items.length()").value(1))
                .andExpect(jsonPath("$.order_items[0].menu_item_id").value(tofu))
                .andReturn().getResponse().getContentAsString();
        line = mapper.readTree(switched).get("order_items").get(0).get("order_item_id").asString();
        mockMvc.perform(delete("/cart/items/" + line).session(customer)
                        .param("expected_cart_id", id).param("expected_cart_version", "3"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.cart_version").value(4))
                .andExpect(jsonPath("$.order_items.length()").value(0));
        mockMvc.perform(delete("/cart").session(customer)
                        .param("expected_cart_id", id).param("expected_cart_version", "4"))
                .andExpect(status().isNoContent());
    }


    @Test
    void anotherCustomersCartLine_shouldBeNotFoundAndStayAsItWas() throws Exception {
        MockHttpSession owner = signUpAndLogin();
        MockHttpSession stranger = signUpAndLogin();
        String cart = addToCart(owner, menuItemOf("Burger King"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        String line = mapper.readTree(cart).get("order_items").get(0).get("order_item_id").asString();

        mockMvc.perform(put("/cart/items/" + line).session(stranger)
                        .contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":7}"))
                .andExpect(status().isNotFound());

        mockMvc.perform(get("/cart").session(owner))
                .andExpect(content().json(cart, JsonCompareMode.STRICT));
    }


    @Test
    void malformedOrIncompleteCartExpectations_shouldNeverFallBackToAnUnconditionalWrite() throws Exception {
        MockHttpSession customer = signUpAndLogin();
        long menuId = menuItemOf("Burger King");
        addToCart(customer, menuId).andExpect(status().isOk());
        for (String invalid : new String[]{"", "-1", "1.1", "9007199254740992"}) {
            mockMvc.perform(delete("/cart").session(customer)
                            .param("expected_cart_id", "1").param("expected_cart_version", invalid))
                    .andExpect(status().isBadRequest());
        }
        for (String invalid : new String[]{"", "01", "0", "-1", "9223372036854775808"}) {
            mockMvc.perform(delete("/cart").session(customer)
                            .param("expected_cart_id", invalid).param("expected_cart_version", "1"))
                    .andExpect(status().isBadRequest());
        }
        mockMvc.perform(delete("/cart").session(customer).param("expected_cart_id", "1"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(delete("/cart").session(customer).param("expected_cart_version", "1"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/cart").session(customer).header("Idempotency-Key", "bad")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"menu_id\":" + menuId + ",\"replace_cart\":true}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(get("/cart").session(customer))
                .andExpect(jsonPath("$.cart_version").value(1))
                .andExpect(jsonPath("$.order_items[0].quantity").value(1));
    }


    @Test
    void checkout_shouldRequireAnotherConfirmationWhenASecondSessionAddsAnItem() throws Exception {
        String email = "cart-confirm-" + System.nanoTime() + "@example.com";
        customerService.signUp(email, "demo123", "Cart", "Confirm");
        MockHttpSession first = login(email, "demo123");
        MockHttpSession second = login(email, "demo123");
        long burger = menuItemOf("Burger King");
        addToCart(first, burger).andExpect(status().isOk());
        mockMvc.perform(get("/cart").session(first))
                .andExpect(jsonPath("$.cart_version").value(1))
                .andExpect(jsonPath("$.order_items[0].quantity").value(1));
        addToCart(second, burger).andExpect(status().isOk());

        String body = """
                {"cardholder_name":"Demo User","card_number":"4242424242424242","expiry":"12/30","cvv":"123",
                 "expected_cart_version":%s}
                """;
        for (String invalid : new String[]{"-1", "1.5", "9007199254740992"}) {
            mockMvc.perform(post("/payments/checkout").session(first).header("Idempotency-Key", "confirm")
                            .contentType(MediaType.APPLICATION_JSON).content(body.formatted(invalid)))
                    .andExpect(status().isBadRequest());
        }
        mockMvc.perform(post("/payments/checkout").session(first).header("Idempotency-Key", "confirm")
                        .contentType(MediaType.APPLICATION_JSON).content(body.formatted(1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CART_CHANGED"));
        mockMvc.perform(get("/cart").param("latest", "true").session(first))
                .andExpect(jsonPath("$.cart_version").value(2))
                .andExpect(jsonPath("$.order_items[0].quantity").value(2));
        mockMvc.perform(post("/payments/checkout").session(first).header("Idempotency-Key", "confirmed")
                        .contentType(MediaType.APPLICATION_JSON).content(body.formatted(2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].quantity").value(2));
    }


    @Test
    void adminCheckout_shouldAlsoCheckTheConfirmedVersion() throws Exception {
        MockHttpSession admin = login("demo@example.com", "demo123");
        mockMvc.perform(delete("/cart").session(admin)).andExpect(status().isNoContent());
        addToCart(admin, menuItemOf("Burger King")).andExpect(status().isOk());
        mockMvc.perform(post("/cart/checkout").session(admin).header("Idempotency-Key", "admin-confirm")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"expected_cart_version\":0}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CART_CHANGED"));
        mockMvc.perform(post("/cart/checkout").session(admin).header("Idempotency-Key", "admin-confirm"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PLACED"));
    }


    @Test
    void clearCart_shouldEmptyTheCartIdempotentlyAndLetAnotherRestaurantIn() throws Exception {
        MockHttpSession customer = signUpAndLogin();
        long burgerItem = menuItemOf("Burger King");
        long tofuItem = menuItemOf("SGD Tofu House");

        addToCart(customer, burgerItem).andExpect(status().isOk());
        addToCart(customer, burgerItem).andExpect(status().isOk());
        addToCart(customer, tofuItem)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CART_RESTAURANT_CONFLICT"));

        mockMvc.perform(delete("/cart").session(customer))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));
        mockMvc.perform(get("/cart").session(customer))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_items.length()").value(0))
                .andExpect(jsonPath("$.total_price").value(0.0));
        // Clearing an empty cart is the same success, so a retried request is safe.
        mockMvc.perform(delete("/cart").session(customer))
                .andExpect(status().isNoContent());

        addToCart(customer, tofuItem).andExpect(status().isOk());
        mockMvc.perform(get("/cart").session(customer))
                .andExpect(jsonPath("$.order_items.length()").value(1))
                .andExpect(jsonPath("$.order_items[0].menu_item_id").value(tofuItem));
    }


    @Test
    void clearCart_forAnAccountWithoutACartRow_shouldBeTheSameSuccess() throws Exception {
        // The demo merchants are seeded by SQL with a login but no carts row.
        String email = "merchant.burgerking@example.com";
        Long customerId = customerService.getCustomerByEmail(email).id();
        Assertions.assertEquals(0, cartRows(customerId));
        MockHttpSession merchant = login(email, "merchant123");

        mockMvc.perform(delete("/cart").session(merchant))
                .andExpect(status().isNoContent())
                .andExpect(content().string(""));
        mockMvc.perform(delete("/cart").session(merchant))
                .andExpect(status().isNoContent());

        Assertions.assertEquals(0, cartRows(customerId), "clearing creates no cart");
    }


    @Test
    void clearCart_shouldRequireALogin() throws Exception {
        mockMvc.perform(delete("/cart"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }


    private org.springframework.test.web.servlet.ResultActions addToCart(MockHttpSession session, long menuItemId)
            throws Exception {
        return mockMvc.perform(post("/cart")
                .session(session)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"menu_id\": " + menuItemId + "}"));
    }


    private long menuItemOf(String restaurantName) {
        return jdbcTemplate.queryForObject("""
                SELECT MIN(menu_items.id)
                FROM menu_items
                JOIN restaurants ON restaurants.id = menu_items.restaurant_id
                WHERE restaurants.name = ?
                """, Long.class, restaurantName);
    }


    private int cartRows(Long customerId) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM carts WHERE customer_id = ?", Integer.class, customerId);
    }


    private MockHttpSession signUpAndLogin() throws Exception {
        String email = "cart-clear-" + System.nanoTime() + "@example.com";
        customerService.signUp(email, "demo123", "Cart", "Clear");
        return login(email, "demo123");
    }


    private MockHttpSession login(String email, String password) throws Exception {
        return (MockHttpSession) mockMvc.perform(post("/login")
                        .param("username", email)
                        .param("password", password))
                .andExpect(status().isOk())
                .andReturn()
                .getRequest()
                .getSession(false);
    }
}
