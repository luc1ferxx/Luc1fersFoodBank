package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.repository.CustomerRepository;
import io.github.luc1ferxx.foodbank.service.CustomerService;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.RequestAttributeSecurityContextRepository;
import org.springframework.session.Session;
import org.springframework.session.SessionRepository;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;


import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;


import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


/**
 * The customer id a session remembers ({@link CustomerService#getCustomerIdByEmail}), through the real form login and
 * the Spring Session filter over a Redis session store, as in production: a session's requests read the customer by
 * email once; a second login sent with the first login's session cookie, which inherits that session's attributes,
 * never gets the first login's customer; and a request authenticated without a session gets no session for this.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("h2")
@Testcontainers(disabledWithoutDocker = true)
class SessionCustomerIdTests {

    private static final String PASSWORD = "demo123";

    @Container
    static GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", REDIS::getFirstMappedPort);
        registry.add("app.security.rate-limit.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SessionRepository<? extends Session> sessionRepository;

    @Autowired
    private StringRedisTemplate redis;

    @Value("${spring.session.data.redis.namespace}:sessions:*")
    private String sessionKeys;

    /**
     * The real repository, whose reads of a customer by email a test counts.
     */
    @MockitoSpyBean
    private CustomerRepository customerRepository;


    @Test
    void theRequestsOfOneSession_shouldReadTheCustomerByEmailOnce() throws Exception {
        String email = signUp();
        Cookie session = login(email, null);
        Mockito.clearInvocations(customerRepository);

        addToCart(session);
        mockMvc.perform(get("/cart").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_items.length()").value(1));

        Mockito.verify(customerRepository, Mockito.times(1)).findByEmail(email);
        Assertions.assertEquals(1, cartQuantityOf(email), "the first request filled the login's own cart");
        Assertions.assertEquals(Map.of(attribute(email), idOf(email)), rememberedIds(session));
    }


    @Test
    void aSecondLoginSentWithTheSameSessionCookie_shouldNeverGetTheFirstLoginsCustomer() throws Exception {
        String first = signUp();
        String second = signUp();
        Cookie firstSession = login(first, null);
        // The first login pays for an order and leaves a line in its cart; its session remembers its id.
        addToCart(firstSession);
        mockMvc.perform(post("/payments/checkout").cookie(firstSession)
                        .header("Idempotency-Key", "session-customer-id-" + System.nanoTime())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"cardholder_name": "First Login", "card_number": "4242424242424242",
                                 "expiry": "12/30", "cvv": "123"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAID"));
        addToCart(firstSession);
        mockMvc.perform(get("/orders").cookie(firstSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));

        Cookie secondSession = login(second, firstSession);

        Assertions.assertNotEquals(firstSession.getValue(), secondSession.getValue(), "the login migrates the session");
        Assertions.assertEquals(Map.of(attribute(first), idOf(first)), rememberedIds(secondSession),
                "the migrated session keeps the first login's id, under the first login's name only");
        mockMvc.perform(get("/cart").cookie(secondSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_items.length()").value(0));
        mockMvc.perform(get("/orders").cookie(secondSession))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        addToCart(secondSession);

        Assertions.assertEquals(1, cartQuantityOf(first), "the first login's cart is as it left it");
        Assertions.assertEquals(1, cartQuantityOf(second));
        Assertions.assertEquals(
                Map.of(attribute(first), idOf(first), attribute(second), idOf(second)),
                rememberedIds(secondSession)
        );
    }


    /**
     * No login of the application is without a session. The request carries its SecurityContext in the attribute that
     * Spring Security's request-scoped repository reads (what spring-security-test's user() does, which is not a
     * dependency here), so it is authenticated and has no session to remember the id in.
     */
    @Test
    void aRequestAuthenticatedWithoutASession_shouldLookTheCustomerUpEveryTimeAndCreateNoSession() throws Exception {
        String email = signUp();
        login(email, null);
        Set<String> sessions = redis.keys(sessionKeys);
        Assertions.assertFalse(sessions.isEmpty(), "the login's session is stored under " + sessionKeys);
        SecurityContext signedIn = new SecurityContextImpl(UsernamePasswordAuthenticationToken.authenticated(
                email, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));
        Mockito.clearInvocations(customerRepository);

        for (int request = 0; request < 2; request++) {
            MvcResult result = mockMvc.perform(get("/cart")
                            .requestAttr(RequestAttributeSecurityContextRepository.DEFAULT_REQUEST_ATTR_NAME, signedIn))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.order_items.length()").value(0))
                    .andReturn();
            Assertions.assertNull(result.getResponse().getCookie("SESSION"));
        }

        Mockito.verify(customerRepository, Mockito.times(2)).findByEmail(email);
        Assertions.assertEquals(sessions, redis.keys(sessionKeys));
    }


    /**
     * Through POST /signup, as a browser does.
     */
    private String signUp() throws Exception {
        String email = "session-customer-id-" + System.nanoTime() + "@example.com";
        mockMvc.perform(post("/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"email": "%s", "password": "%s", "first_name": "Session", "last_name": "Customer"}
                                """.formatted(email, PASSWORD)))
                .andExpect(status().isCreated());
        return email;
    }


    /**
     * POST /login, sent with {@code sessionCookie} when there is one, and the session cookie of the answer.
     */
    private Cookie login(String email, Cookie sessionCookie) throws Exception {
        MockHttpServletRequestBuilder request = post("/login").param("username", email).param("password", PASSWORD);
        if (sessionCookie != null) {
            request.cookie(sessionCookie);
        }
        Cookie session = mockMvc.perform(request)
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getCookie("SESSION");
        Assertions.assertNotNull(session, "a login answers with its session cookie");
        return session;
    }


    private void addToCart(Cookie session) throws Exception {
        Long menuItemId = jdbcTemplate.queryForObject("SELECT MIN(id) FROM menu_items", Long.class);
        mockMvc.perform(post("/cart").cookie(session)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"menu_id\": " + menuItemId + "}"))
                .andExpect(status().isOk());
    }


    private Long idOf(String email) {
        return jdbcTemplate.queryForObject("SELECT id FROM customers WHERE email = ?", Long.class, email);
    }


    /**
     * The quantities in the login's cart, added up: a second add of the same dish raises its line's quantity.
     */
    private int cartQuantityOf(String email) {
        return jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(order_items.quantity), 0)
                FROM order_items
                JOIN carts ON carts.id = order_items.cart_id
                WHERE carts.customer_id = ?
                """, Integer.class, idOf(email));
    }


    private static String attribute(String email) {
        return CustomerService.CUSTOMER_ID_ATTRIBUTE_PREFIX + email;
    }


    /**
     * The customer ids in the stored session of this cookie, by attribute name.
     */
    private Map<String, Object> rememberedIds(Cookie sessionCookie) {
        String sessionId = new String(Base64.getDecoder().decode(sessionCookie.getValue()), StandardCharsets.UTF_8);
        Session session = sessionRepository.findById(sessionId);
        Assertions.assertNotNull(session, "the session is in the store");
        Map<String, Object> ids = new TreeMap<>();
        for (String name : session.getAttributeNames()) {
            if (name.startsWith(CustomerService.CUSTOMER_ID_ATTRIBUTE_PREFIX)) {
                ids.put(name, session.getAttribute(name));
            }
        }
        return ids;
    }
}
