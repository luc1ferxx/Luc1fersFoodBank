package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.aftersales.AfterSalesActor;
import io.github.luc1ferxx.foodbank.aftersales.AfterSalesCaseRepository;
import io.github.luc1ferxx.foodbank.aftersales.AfterSalesTransitions;
import io.github.luc1ferxx.foodbank.aftersales.AfterSalesTrigger;
import io.github.luc1ferxx.foodbank.fulfilment.dispatch.DispatchService;
import io.github.luc1ferxx.foodbank.fulfilment.merchant.MerchantAfterSalesInboxService;
import io.github.luc1ferxx.foodbank.fulfilment.merchant.MerchantInboxService;
import io.github.luc1ferxx.foodbank.fulfilment.order.OrderLifecycleCommands;
import io.github.luc1ferxx.foodbank.messaging.AfterSalesEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.OrderEventEnvelope;
import io.github.luc1ferxx.foodbank.messaging.contract.EventContracts;
import io.github.luc1ferxx.foodbank.messaging.contract.EventTopic;
import io.github.luc1ferxx.foodbank.model.OrderActor;
import io.github.luc1ferxx.foodbank.model.OrderDto;
import io.github.luc1ferxx.foodbank.model.OrderStatus;
import io.github.luc1ferxx.foodbank.money.Money;
import io.github.luc1ferxx.foodbank.service.CartService;
import io.github.luc1ferxx.foodbank.service.OrderService;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.micrometer.tracing.test.autoconfigure.AutoConfigureTracing;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;


import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;


import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=" +
                "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration"
})
@AutoConfigureMockMvc
// Spring Boot tests set management.tracing.export.enabled=false unless asked for, which also switches W3C propagation
// off; the trace id contract needs W3C extraction. Span export stays off (management.tracing.export.otlp.enabled
// follows TRACING_EXPORT_ENABLED, false by default).
@AutoConfigureTracing
@ActiveProfiles("h2")
class ApiContractIntegrationTests {

    private static final String CARD = """
            {"cardholder_name": "Money User", "card_number": "4242424242424242", "expiry": "12/30", "cvv": "123"}
            """;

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
    private CartService cartService;

    @Autowired
    private OrderService orderService;

    @Autowired
    private AfterSalesTransitions afterSalesTransitions;

    @Autowired
    private AfterSalesCaseRepository afterSalesCaseRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private MerchantAfterSalesInboxService merchantAfterSalesInboxService;

    @Autowired
    private EventContracts eventContracts;

    @Autowired
    private MerchantInboxService merchantInboxService;

    @Autowired
    private DispatchService dispatchService;


    /**
     * Error bodies and the X-Trace-Id header carry the OpenTelemetry trace id; callers join a trace with a W3C
     * traceparent header.
     */
    private static String traceParent(String traceId) {
        return "00-" + traceId + "-00f067aa0ba902b7-01";
    }


    @Test
    void openApiDocs_shouldBePublicAndDescribeApiPaths() throws Exception {
        mockMvc.perform(get("/v3/api-docs")
                        .header("traceparent", traceParent("0af7651916cd43dd8448eb211c80319c")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.openapi").exists())
                .andExpect(jsonPath("$.paths['/cart']").exists());
        // springdoc writes the YAML itself, so WebConfig's removal of Spring's YAML converter leaves it alone. Signed
        // in: the public rule covers /v3/api-docs/**, which this sibling path is not under.
        mockMvc.perform(get("/v3/api-docs.yaml").session(logIn("demo@example.com", "demo123")))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("openapi:")));
    }


    @Test
    void signup_whenRequestBodyIsInvalid_shouldReturnUnifiedValidationErrorWithTraceId() throws Exception {
        mockMvc.perform(post("/signup")
                        .header("traceparent", traceParent("4bf92f3577b34da6a3ce929d0e0e4736"))
                        // Ignored while a span is in scope: the OpenTelemetry trace id wins.
                        .header("X-Trace-Id", "trace-validation-123")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "email": "",
                                  "password": ""
                                }
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(header().string("X-Trace-Id", "4bf92f3577b34da6a3ce929d0e0e4736"))
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value("Request validation failed"))
                .andExpect(jsonPath("$.trace_id").value("4bf92f3577b34da6a3ce929d0e0e4736"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/signup"))
                .andExpect(jsonPath("$.timestamp").exists());
    }


    @Test
    void signup_whenEmailAlreadyExists_shouldPreserveConflictStatusWithUnifiedError() throws Exception {
        String email = "contract-" + System.nanoTime() + "@example.com";
        String body = """
                {
                  "email": "%s",
                  "password": "demo123",
                  "first_name": "Contract",
                  "last_name": "User"
                }
                """.formatted(email);

        mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated());

        mockMvc.perform(post("/signup")
                        .header("traceparent", traceParent("5b8efff798038103d269b633813fc60c"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isConflict())
                .andExpect(header().string("X-Trace-Id", "5b8efff798038103d269b633813fc60c"))
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Email already exists"))
                .andExpect(jsonPath("$.trace_id").value("5b8efff798038103d269b633813fc60c"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.path").value("/signup"));
    }


    /**
     * BCrypt reads at most 72 bytes of a password, and Spring Security 7's encoder throws for a longer one: the signup
     * answers 400 before it writes anything. The limit is in UTF-8 bytes, not characters: 25 times 密 (75 bytes) is
     * refused, and 24 times (72 bytes) signs up and logs in.
     */
    @Test
    void signup_whenThePasswordIsOver72Bytes_shouldAnswer400AndCreateNoAccount() throws Exception {
        String email = "long-password-" + System.nanoTime() + "@example.com";
        String signup = """
                {"email": "%s", "password": "%s", "first_name": "Long", "last_name": "Password"}
                """;

        mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signup.formatted(email, "密".repeat(25))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Password must be at most 72 bytes"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/signup"));
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM customers WHERE email = ?", Integer.class, email));

        String atTheLimit = "密".repeat(24);
        mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signup.formatted(email, atTheLimit)))
                .andExpect(status().isCreated());
        logIn(email, atTheLimit);
    }


    /**
     * A first or last name takes at most 100 characters. A body over 1 MiB, the Ingress's limit, is refused while it
     * is read (spring.jackson.factory.constraints.read.max-document-length), before validation could look at it:
     * Jackson's own limits let a string of 100,000,000 characters through.
     */
    @Test
    void signup_whenANameIsOver100CharactersOrTheBodyOver1MiB_shouldAnswer400AndCreateNoAccount() throws Exception {
        String email = "long-name-" + System.nanoTime() + "@example.com";
        String signup = """
                {"email": "%s", "password": "demo123", "first_name": "%s", "last_name": "%s"}
                """;

        for (String tooLong : List.of(
                signup.formatted(email, "n".repeat(101), "Name"),
                signup.formatted(email, "Long", "n".repeat(101)))) {
            mockMvc.perform(post("/signup").contentType(MediaType.APPLICATION_JSON).content(tooLong))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signup.formatted(email, "Long", "n".repeat(2_000_000))))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Malformed or missing request body"));
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM customers WHERE email = ?", Integer.class, email));

        mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(signup.formatted(email, "n".repeat(100), "n".repeat(100))))
                .andExpect(status().isCreated());
    }


    /**
     * A name takes no control character (U+0000 to U+001F, U+007F). PostgreSQL refuses U+0000 in text, which the
     * signup answered 409 "Email already exists"; H2 stores it. The JSON escapes stay escapes here: a raw NUL in the
     * body would be malformed JSON instead.
     */
    @Test
    void signup_whenANameHoldsAControlCharacter_shouldAnswer400AndCreateNoAccount() throws Exception {
        String email = "control-character-" + System.nanoTime() + "@example.com";
        String signup = """
                {"email": "%s", "password": "demo123", "first_name": "%s", "last_name": "%s"}
                """;

        for (String refused : List.of(
                signup.formatted(email, "Ann\\u0000", "Lee"),
                signup.formatted(email, "Ann", "Lee\\t"))) {
            mockMvc.perform(post("/signup").contentType(MediaType.APPLICATION_JSON).content(refused))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        }
        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM customers WHERE email = ?", Integer.class, email));
    }


    /**
     * An empty body, a fraction for a whole number, a parameter of the wrong type and a missing header get 400 with a
     * fixed message, not the framework's: that names the controller method's Java signature for the missing body and
     * the field's Java type for the fraction, quotes the value for the type mismatch and names the parameter's Java
     * type for the missing header. The payment checkout takes its body as optional and answers a missing one itself.
     */
    @Test
    void malformedRequests_shouldAnswer400WithAFixedMessage() throws Exception {
        String email = "malformed-" + System.nanoTime() + "@example.com";
        mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "demo123", "first_name": "Malformed", "last_name": "User"}
                                """.formatted(email)))
                .andExpect(status().isCreated());
        MockHttpSession session = (MockHttpSession) mockMvc.perform(post("/login")
                        .param("username", email)
                        .param("password", "demo123"))
                .andExpect(status().isOk())
                .andReturn()
                .getRequest()
                .getSession(false);
        mockMvc.perform(post("/orders/{orderId}/cancel", 1).session(session))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Missing request header 'Idempotency-Key'"))
                .andExpect(jsonPath("$.status").value(400));

        mockMvc.perform(post("/signup").contentType(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Malformed or missing request body"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/signup"));

        mockMvc.perform(post("/payments/checkout").session(session).header("Idempotency-Key", "no-body-" + email))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Payment details are required"));

        mockMvc.perform(put("/cart/items/{orderItemId}", 1)
                        .session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\": 1.5}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Malformed or missing request body"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.path").value("/cart/items/1"));

        mockMvc.perform(get("/restaurant/{restaurantId}/menu", "abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(jsonPath("$.message").value("Invalid value for parameter 'restaurantId'"))
                .andExpect(jsonPath("$.status").value(400));
    }


    /**
     * A quantity over StockService.MAX_STOCK is refused before the cart is looked at. The bound itself passes: the 404 is
     * for a line this customer does not have.
     */
    @Test
    void updateCartItem_whenTheQuantityIsOverTheLargestStockLimit_shouldAnswer400() throws Exception {
        MockHttpSession session = signUpAndLogIn("cart-quantity-");

        mockMvc.perform(put("/cart/items/{orderItemId}", 1)
                        .session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\": 1000001}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mockMvc.perform(put("/cart/items/{orderItemId}", 1)
                        .session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\": 1000000}"))
                .andExpect(status().isNotFound());
    }


    @Test
    void addToCart_whenCartHoldsAnotherRestaurant_shouldReturnConflictWithCartRestaurantCode() throws Exception {
        String email = "cart-contract-" + System.nanoTime() + "@example.com";
        mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "demo123", "first_name": "Cart", "last_name": "User"}
                                """.formatted(email)))
                .andExpect(status().isCreated());
        MockHttpSession session = (MockHttpSession) mockMvc.perform(post("/login")
                        .param("username", email)
                        .param("password", "demo123"))
                .andExpect(status().isOk())
                .andReturn()
                .getRequest()
                .getSession(false);
        Long otherRestaurantItemId = jdbcTemplate.queryForObject(
                "SELECT MIN(id) FROM menu_items WHERE restaurant_id <> (SELECT restaurant_id FROM menu_items WHERE id = 1)",
                Long.class
        );

        mockMvc.perform(post("/cart")
                        .session(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"menu_id\": 1}"))
                .andExpect(status().isOk());
        mockMvc.perform(post("/cart")
                        .session(session)
                        .header("traceparent", traceParent("c0a1f3e2d4b5968778695a4b3c2d1e0f"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"menu_id\": %d}".formatted(otherRestaurantItemId)))
                .andExpect(status().isConflict())
                .andExpect(header().string("X-Trace-Id", "c0a1f3e2d4b5968778695a4b3c2d1e0f"))
                .andExpect(jsonPath("$.code").value("CART_RESTAURANT_CONFLICT"))
                .andExpect(jsonPath("$.trace_id").value("c0a1f3e2d4b5968778695a4b3c2d1e0f"))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.path").value("/cart"));
    }


    @Test
    void protectedEndpoint_whenUnauthenticated_shouldReturnUnifiedUnauthorizedError() throws Exception {
        mockMvc.perform(get("/cart")
                        .header("traceparent", traceParent("a3ce929d0e0e47364bf92f3577b34da6")))
                .andExpect(status().isUnauthorized())
                .andExpect(header().string("X-Trace-Id", "a3ce929d0e0e47364bf92f3577b34da6"))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.message").value("Authentication required"))
                .andExpect(jsonPath("$.trace_id").value("a3ce929d0e0e47364bf92f3577b34da6"))
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.path").value("/cart"));
    }


    /**
     * Only a POST ends the session; a signed-in GET, PUT or DELETE is an unknown path (404). With CSRF off, Spring
     * Security's default logout matcher also takes those three, and a browser sends the SameSite=Lax session cookie
     * on a top-level GET from another site, so a link there signed the user out.
     */
    @Test
    void logout_shouldEndTheSessionOnlyOnPost() throws Exception {
        MockHttpSession session = signUpAndLogIn("logout-");

        for (MockHttpServletRequestBuilder notPost : List.of(get("/logout"), put("/logout"), delete("/logout"))) {
            mockMvc.perform(notPost.session(session)).andExpect(status().isNotFound());
            mockMvc.perform(get("/me").session(session)).andExpect(status().isOk());
        }

        mockMvc.perform(post("/logout").session(session)).andExpect(status().isOk());
        mockMvc.perform(get("/me").session(session)).andExpect(status().isUnauthorized());
    }


    /**
     * SameSite=Lax keeps the session cookie off a cross-site POST but not off one from another host of the same site,
     * and a merchant's accept takes no body, so a plain form could send it. A write the browser marks same-site or
     * cross-site (Sec-Fetch-Site) is refused before its handler runs; the SPA's same-origin fetch and a client without
     * the header (curl, k6) reach it, here for an order no inbox holds (404). Reads stay open to every site.
     */
    @Test
    void aWriteFromAnotherSiteOrHost_shouldBeRefusedBeforeItsHandlerRuns() throws Exception {
        MockHttpSession merchant = logIn("merchant.burgerking@example.com", "merchant123");

        for (String otherSite : List.of("same-site", "cross-site")) {
            mockMvc.perform(post("/merchant/orders/{orderId}/accept", 999999)
                            .session(merchant)
                            .header("Sec-Fetch-Site", otherSite))
                    .andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                    .andExpect(jsonPath("$.message").value("Access denied"))
                    .andExpect(jsonPath("$.path").value("/merchant/orders/999999/accept"));
        }
        mockMvc.perform(post("/merchant/orders/{orderId}/accept", 999999)
                        .session(merchant)
                        .header("Sec-Fetch-Site", "same-origin"))
                .andExpect(status().isNotFound());
        mockMvc.perform(post("/merchant/orders/{orderId}/accept", 999999).session(merchant))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/restaurants/menu").header("Sec-Fetch-Site", "cross-site"))
                .andExpect(status().isOk());
    }


    /**
     * The login and the logout answer before any authorizeHttpRequests rule, and a login needs no cookie: a form from
     * another site signs no one in (login CSRF), and one from another host of the site signs no one out.
     */
    @Test
    void theLoginAndTheLogout_shouldRefuseAFormFromAnotherSiteOrHost() throws Exception {
        HttpSession signedIn = mockMvc.perform(post("/login")
                        .header("Sec-Fetch-Site", "cross-site")
                        .param("username", "merchant.burgerking@example.com")
                        .param("password", "merchant123"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"))
                .andReturn()
                .getRequest()
                .getSession(false);
        Assertions.assertNull(signedIn, "a refused login creates no session");

        MockHttpSession merchant = logIn("merchant.burgerking@example.com", "merchant123");
        mockMvc.perform(post("/logout").session(merchant).header("Sec-Fetch-Site", "same-site"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mockMvc.perform(get("/me").session(merchant)).andExpect(status().isOk());
    }


    /**
     * The field order and formats of the API's JSON are those of Jackson 2 (declaration order, ISO-8601 instants):
     * clients and the catalog ETag see the same bytes after the Jackson 3 switch.
     */
    @Test
    void jsonBodies_shouldKeepTheFieldOrderOfTheirDeclaration() throws Exception {
        String error = mockMvc.perform(get("/cart"))
                .andExpect(status().isUnauthorized())
                .andReturn()
                .getResponse()
                .getContentAsString();
        Assertions.assertEquals(List.of("code", "message", "trace_id", "status", "path", "timestamp"), keys(error), error);
        Assertions.assertTrue(
                error.matches(".*\"timestamp\":\"\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z\"}"),
                () -> "ISO-8601 instant expected: " + error
        );

        String menu = mockMvc.perform(get("/restaurant/1/menu"))
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsString();
        String firstItem = menu.substring(0, menu.indexOf('}') + 1);
        Assertions.assertEquals(
                List.of("id", "restaurant_id", "name", "description", "price", "currency", "image_url"),
                keys(firstItem),
                firstItem
        );
    }


    /**
     * Every amount in a response has a sibling currency field (ISO 4217); the amounts keep their names and stay JSON
     * numbers.
     */
    @Test
    void moneyFields_shouldEachComeWithTheirCurrency() throws Exception {
        mockMvc.perform(get("/restaurants/menu"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].currency").value("USD"))
                .andExpect(jsonPath("$[0].menu_items[0].price").isNumber())
                .andExpect(jsonPath("$[0].menu_items[0].currency").value("USD"));
        mockMvc.perform(get("/restaurant/1/menu"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].price").value(4.89))
                .andExpect(jsonPath("$[0].currency").value("USD"));

        MockHttpSession session = signUpAndLogIn("money-contract-");
        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/cart")
                            .session(session)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"menu_id\": 1}"))
                    .andExpect(status().isOk());
        }
        mockMvc.perform(get("/cart").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total_price").value(9.78))
                .andExpect(jsonPath("$.currency").value("USD"))
                .andExpect(jsonPath("$.order_items[0].price").value(4.89))
                .andExpect(jsonPath("$.order_items[0].currency").value("USD"));
        mockMvc.perform(post("/payments/checkout")
                        .session(session)
                        .header("Idempotency-Key", "money-contract-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(CARD))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total_price").value(9.78))
                .andExpect(jsonPath("$.currency").value("USD"))
                .andExpect(jsonPath("$.items[0].price").value(4.89))
                .andExpect(jsonPath("$.items[0].currency").value("USD"));
        mockMvc.perform(get("/orders").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].total_price").value(9.78))
                .andExpect(jsonPath("$[0].currency").value("USD"))
                .andExpect(jsonPath("$[0].items[0].currency").value("USD"));
        mockMvc.perform(get("/cart").session(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total_price").value(0))
                .andExpect(jsonPath("$.currency").value("USD"));
    }


    /**
     * Both checkouts take an Idempotency-Key of up to 255 characters, like the order and after-sales commands, and
     * answer a longer one with their 400: on PostgreSQL a key of a few thousand characters can be too large for the
     * unique index of idempotency_requests, a 500. The refusal writes nothing, so the same carts then check out.
     */
    @Test
    void checkouts_shouldRefuseAnIdempotencyKeyOver255Characters() throws Exception {
        MockHttpSession customer = signUpAndLogIn("long-key-");
        MockHttpSession admin = logIn("demo@example.com", "demo123");
        cartService.clearCart(jdbcTemplate.queryForObject(
                "SELECT id FROM customers WHERE email = 'demo@example.com'", Long.class));
        for (MockHttpSession session : List.of(customer, admin)) {
            mockMvc.perform(post("/cart")
                            .session(session)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"menu_id\": 1}"))
                    .andExpect(status().isOk());
        }
        String tooLong = "k".repeat(256);
        ResultMatcher[] refused = {
                status().isBadRequest(),
                jsonPath("$.code").value("BAD_REQUEST"),
                jsonPath("$.message").value("Idempotency-Key header must be 255 characters or fewer")
        };

        mockMvc.perform(paidCheckout(customer, tooLong)).andExpectAll(refused);
        mockMvc.perform(unpaidCheckout(admin, tooLong)).andExpectAll(refused);

        Assertions.assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM idempotency_requests WHERE idempotency_key = ?", Integer.class, tooLong));
        mockMvc.perform(paidCheckout(customer, "k".repeat(255)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"));
        mockMvc.perform(unpaidCheckout(admin, "k".repeat(255)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PLACED"));
    }


    /**
     * The after-sales bodies of ADR 0002 section 11.5 in declaration order (null fields omitted), every amount with a
     * sibling currency, and order numbers as strings: a request just opened, the same case once its counter-offer was
     * accepted (offer, approval, merchant answer and refund), its lines, history steps and refund, and the overview
     * with an order that can get a request. The merchant's view of the counter-offered case and the admin's refund list
     * (last_error included) are locked the same way.
     */
    @Test
    void afterSalesBodies_shouldKeepTheFieldOrderOfTheirDeclaration() throws Exception {
        String email = "after-sales-contract-" + System.nanoTime() + "@example.com";
        MockHttpSession session = signUpAndLogInAs(email);
        Long customerId = jdbcTemplate.queryForObject("SELECT id FROM customers WHERE email = ?", Long.class, email);
        cartService.addMenuItemToCart(customerId, 1L);
        cartService.addMenuItemToCart(customerId, 1L);
        OrderDto order = cartService.checkoutWithIdempotency(customerId, "PAID", UUID.randomUUID().toString());
        orderService.transitionRestaurantOrder(order.id(), order.restaurantId(),
                OrderStatus.PAID, OrderStatus.ACCEPTED, null, OrderActor.system());
        orderService.transitionRestaurantOrder(order.id(), order.restaurantId(),
                OrderStatus.ACCEPTED, OrderStatus.PREPARING, null, OrderActor.system());
        Assertions.assertEquals(OrderLifecycleCommands.DeliveryCompletion.COMPLETED,
                orderService.completeDeliveredOrder(order.id(), OrderActor.system()));

        JsonNode overview = json(mockMvc.perform(get("/after-sales/cases").session(session))
                .andExpect(status().isOk()));
        Assertions.assertEquals(List.of("cases", "eligible_orders"), List.copyOf(overview.propertyNames()));
        JsonNode eligible = overview.get("eligible_orders").get(0);
        Assertions.assertEquals(List.of("order_id", "order_no", "attempt_no", "request_deadline"),
                List.copyOf(eligible.propertyNames()));
        Assertions.assertTrue(eligible.get("order_no").isString());

        JsonNode opened = json(mockMvc.perform(post("/orders/{id}/after-sales", order.id())
                        .session(session)
                        .header("Idempotency-Key", "contract-open-" + order.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"scope": "WHOLE_ORDER", "reason_code": "MISSING_ITEM", "description": "Missing."}
                                """))
                .andExpect(status().isOk()));
        Assertions.assertEquals(
                List.of("id", "order_id", "order_no", "restaurant_id", "kind", "attempt_no", "status", "reason_code",
                        "description", "requested_amount", "currency", "lines", "deadline_at", "history",
                        "created_at", "updated_at"),
                List.copyOf(opened.propertyNames())
        );
        Assertions.assertTrue(opened.get("order_no").isString());
        Assertions.assertEquals(9.78, opened.get("requested_amount").asDouble());
        Assertions.assertEquals("USD", opened.get("currency").asString());
        Assertions.assertEquals(List.of("order_item_id", "menu_item_name", "quantity", "unit_price", "amount",
                "currency"), List.copyOf(opened.get("lines").get(0).propertyNames()));
        Assertions.assertEquals("USD", opened.get("lines").get(0).get("currency").asString());
        Assertions.assertEquals(List.of("action", "to_status", "actor_type", "amount", "currency", "occurred_at"),
                List.copyOf(opened.get("history").get(0).propertyNames()));

        long caseId = opened.get("id").asLong();
        Long merchantId = jdbcTemplate.queryForObject(
                "SELECT id FROM customers WHERE email = 'merchant.burgerking@example.com'", Long.class);
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> afterSalesTransitions.fire(
                afterSalesCaseRepository.lockById(caseId),
                new AfterSalesTransitions.Command(AfterSalesTrigger.MERCHANT_OFFER, AfterSalesActor.MERCHANT,
                        merchantId, Money.of("4.89", "USD"), "One portion was there.", null)
        ));
        // Kafka is off here: hand the case's events to the merchant's inbox in order, as its consumer would.
        jdbcTemplate.queryForList("""
                        SELECT payload
                        FROM outbox_events
                        WHERE aggregate_type = 'AFTER_SALES_CASE' AND aggregate_id = ?
                        ORDER BY aggregate_sequence
                        """, String.class, caseId)
                .forEach(payload -> merchantAfterSalesInboxService.handle(
                        eventContracts.read(EventTopic.AFTER_SALES_EVENTS, payload, AfterSalesEventEnvelope.class)));
        JsonNode merchantCase = json(mockMvc.perform(get("/merchant/after-sales")
                        .session(logIn("merchant.burgerking@example.com", "merchant123")))
                .andExpect(status().isOk())).get(0);
        Assertions.assertEquals(
                List.of("case_id", "order_id", "order_no", "status", "reason_code", "description", "lines",
                        "requested_amount", "offered_amount", "currency", "merchant_decision", "merchant_note",
                        "deadline_at", "opened_at", "updated_at"),
                List.copyOf(merchantCase.propertyNames())
        );
        Assertions.assertEquals(caseId, merchantCase.get("case_id").asLong());
        Assertions.assertTrue(merchantCase.get("order_no").isString());
        Assertions.assertEquals(4.89, merchantCase.get("offered_amount").asDouble());
        Assertions.assertEquals("USD", merchantCase.get("currency").asString());
        Assertions.assertEquals(List.of("order_item_id", "menu_item_name", "quantity", "unit_price", "amount",
                "currency"), List.copyOf(merchantCase.get("lines").get(0).propertyNames()));
        Assertions.assertEquals("USD", merchantCase.get("lines").get(0).get("currency").asString());
        JsonNode accepted = json(mockMvc.perform(post("/after-sales/cases/{id}/accept-offer", caseId)
                        .session(session)
                        .header("Idempotency-Key", "contract-accept-" + caseId))
                .andExpect(status().isOk()));
        Assertions.assertEquals(
                List.of("id", "order_id", "order_no", "restaurant_id", "kind", "attempt_no", "status", "reason_code",
                        "description", "requested_amount", "offered_amount", "approved_amount", "currency", "lines",
                        "merchant_decision", "merchant_note", "resolution", "refund", "history", "created_at",
                        "updated_at"),
                List.copyOf(accepted.propertyNames())
        );
        Assertions.assertEquals(4.89, accepted.get("offered_amount").asDouble());
        Assertions.assertEquals(4.89, accepted.get("approved_amount").asDouble());
        JsonNode refund = accepted.get("refund");
        Assertions.assertEquals(
                List.of("id", "case_id", "order_id", "order_no", "amount", "currency", "status", "attempts",
                        "next_attempt_at", "created_at"),
                List.copyOf(refund.propertyNames())
        );
        Assertions.assertTrue(refund.get("order_no").isString());
        Assertions.assertEquals("USD", refund.get("currency").asString());
        Assertions.assertEquals(
                List.of("action", "from_status", "to_status", "actor_type", "amount", "currency", "note",
                        "occurred_at"),
                List.copyOf(accepted.get("history").get(1).propertyNames())
        );

        JsonNode listed = json(mockMvc.perform(get("/after-sales/cases").session(session))
                .andExpect(status().isOk())).get("cases").get(0);
        Assertions.assertEquals(caseId, listed.get("id").asLong());
        Assertions.assertFalse(listed.has("history"), "lists carry no history");
        Assertions.assertTrue(listed.has("refund"));

        long refundId = refund.get("id").asLong();
        jdbcTemplate.update("UPDATE refunds SET last_error = 'simulated gateway timeout' WHERE id = ?", refundId);
        JsonNode adminRefunds = json(mockMvc.perform(get("/admin/refunds")
                        .param("status", "PENDING")
                        .param("limit", "100")
                        .session(logIn("demo@example.com", "demo123")))
                .andExpect(status().isOk()));
        Assertions.assertTrue(adminRefunds.isArray());
        JsonNode adminRefund = null;
        for (JsonNode candidate : adminRefunds) {
            if (candidate.get("id").asLong() == refundId) {
                adminRefund = candidate;
            }
        }
        Assertions.assertNotNull(adminRefund, adminRefunds::toString);
        Assertions.assertEquals(
                List.of("id", "case_id", "order_id", "order_no", "amount", "currency", "status", "attempts",
                        "last_error", "next_attempt_at", "created_at"),
                List.copyOf(adminRefund.propertyNames())
        );
        Assertions.assertTrue(adminRefund.get("order_no").isString());
        Assertions.assertEquals(4.89, adminRefund.get("amount").asDouble());
        Assertions.assertEquals("USD", adminRefund.get("currency").asString());
        Assertions.assertEquals("simulated gateway timeout", adminRefund.get("last_error").asString());
    }


    /**
     * The merchant's inbox and the rider's deliveries in declaration order, with the order's public number as a string
     * right after order_id (V14: the order events, version 2, carry it to both modules). Null fields are omitted,
     * except in the rider's view, which keeps every other field. Kafka is off here: the order's events go from the
     * outbox to the merchant inbox and to dispatch by hand, as their consumers would hand them.
     */
    @Test
    void merchantAndRiderBodies_shouldCarryTheOrderNumberRightAfterTheOrderId() throws Exception {
        String email = "fulfilment-contract-" + System.nanoTime() + "@example.com";
        signUpAndLogInAs(email);
        Long customerId = jdbcTemplate.queryForObject("SELECT id FROM customers WHERE email = ?", Long.class, email);
        cartService.addMenuItemToCart(customerId, 1L);
        OrderDto order = cartService.checkoutWithIdempotency(customerId, "PAID", UUID.randomUUID().toString());
        String orderNo = String.valueOf(order.orderNo());
        merchantInboxService.handle(latestOrderEvent(order.id(), "order.paid"));
        MockHttpSession merchant = logIn("merchant.burgerking@example.com", "merchant123");
        List<String> merchantOrderFields = List.of("order_id", "order_no", "restaurant_id", "customer_id", "status",
                "total_price", "currency", "items", "paid_at", "updated_at");

        JsonNode inboxRow = withField(json(mockMvc.perform(get("/merchant/orders").session(merchant))
                .andExpect(status().isOk())), "order_id", order.id());
        List<String> waitingFields = new ArrayList<>(merchantOrderFields);
        waitingFields.add("accept_by");
        Assertions.assertEquals(waitingFields, List.copyOf(inboxRow.propertyNames()));
        Assertions.assertTrue(inboxRow.get("accept_by").isString(), inboxRow.toString());
        Assertions.assertTrue(inboxRow.get("order_no").isString(), inboxRow.toString());
        Assertions.assertEquals(orderNo, inboxRow.get("order_no").asString());
        JsonNode accepted = json(mockMvc.perform(post("/merchant/orders/{id}/accept", order.id()).session(merchant))
                .andExpect(status().isOk()));
        Assertions.assertEquals(merchantOrderFields, List.copyOf(accepted.propertyNames()));
        Assertions.assertFalse(accepted.has("accept_by"), "Acceptance closes the deadline");
        Assertions.assertEquals(orderNo, accepted.get("order_no").asString());

        dispatchService.handle(latestOrderEvent(order.id(), "order.accepted"));
        String riderEmail = jdbcTemplate.queryForObject("""
                SELECT customers.email
                FROM deliveries
                JOIN riders ON riders.id = deliveries.rider_id
                JOIN customers ON customers.id = riders.customer_id
                WHERE deliveries.order_id = ?
                """, String.class, order.id());
        JsonNode delivery = withField(json(mockMvc.perform(get("/rider/deliveries")
                        .session(logIn(riderEmail, "rider123")))
                .andExpect(status().isOk())), "order_id", order.id());
        Assertions.assertEquals(
                List.of("delivery_id", "order_id", "order_no", "restaurant_id", "restaurant_name", "status",
                        "assigned_at", "picked_up_at", "delivered_at"),
                List.copyOf(delivery.propertyNames())
        );
        Assertions.assertTrue(delivery.get("order_no").isString(), delivery.toString());
        Assertions.assertEquals(orderNo, delivery.get("order_no").asString());
        Assertions.assertTrue(delivery.get("picked_up_at").isNull(), delivery.toString());
    }


    /**
     * The order event of {@code eventType} the order wrote last, read from the outbox as its consumers read it.
     */
    private OrderEventEnvelope latestOrderEvent(Long orderId, String eventType) {
        String payload = jdbcTemplate.queryForObject("""
                SELECT payload
                FROM outbox_events
                WHERE aggregate_type = 'ORDER' AND aggregate_id = ? AND event_type = ?
                ORDER BY id DESC
                LIMIT 1
                """, String.class, orderId, eventType);
        return eventContracts.read(EventTopic.ORDER_EVENTS, payload, OrderEventEnvelope.class);
    }


    /**
     * The element of the JSON array {@code array} whose {@code field} is {@code value}.
     */
    private static JsonNode withField(JsonNode array, String field, long value) {
        for (JsonNode element : array) {
            if (element.path(field).asLong() == value) {
                return element;
            }
        }
        throw new AssertionError("No element with " + field + " " + value + " in " + array);
    }


    private static MockHttpServletRequestBuilder paidCheckout(MockHttpSession session, String idempotencyKey) {
        return post("/payments/checkout")
                .session(session)
                .header("Idempotency-Key", idempotencyKey)
                .contentType(MediaType.APPLICATION_JSON)
                .content(CARD);
    }


    private static MockHttpServletRequestBuilder unpaidCheckout(MockHttpSession admin, String idempotencyKey) {
        return post("/cart/checkout")
                .session(admin)
                .header("Idempotency-Key", idempotencyKey);
    }


    private JsonNode json(ResultActions result) throws Exception {
        return objectMapper.readTree(result.andReturn().getResponse().getContentAsString());
    }


    private MockHttpSession signUpAndLogIn(String emailPrefix) throws Exception {
        return signUpAndLogInAs(emailPrefix + System.nanoTime() + "@example.com");
    }


    private MockHttpSession signUpAndLogInAs(String email) throws Exception {
        mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "demo123", "first_name": "Money", "last_name": "User"}
                                """.formatted(email)))
                .andExpect(status().isCreated());
        return logIn(email, "demo123");
    }


    private MockHttpSession logIn(String email, String password) throws Exception {
        return (MockHttpSession) mockMvc.perform(post("/login")
                        .param("username", email)
                        .param("password", password))
                .andExpect(status().isOk())
                .andReturn()
                .getRequest()
                .getSession(false);
    }


    private static List<String> keys(String json) {
        Matcher matcher = Pattern.compile("\"([a-z_]+)\":").matcher(json);
        List<String> keys = new ArrayList<>();
        while (matcher.find()) {
            keys.add(matcher.group(1));
        }
        return keys;
    }
}
