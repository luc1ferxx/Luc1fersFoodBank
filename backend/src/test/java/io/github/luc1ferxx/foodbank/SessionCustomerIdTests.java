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
import java.time.Duration;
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
 * never gets the first login's customer; a session whose login changed rows in the database gets the database's answer
 * once the id it remembers is 5 minutes old; and a request authenticated without a session gets no session for this.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("h2")
@Testcontainers(disabledWithoutDocker = true)
class SessionCustomerIdTests {

    private static final String PASSWORD = "demo123";

    /**
     * How long a session answers with the customer id it remembers, as the Javadoc of getCustomerIdByEmail states it.
     */
    private static final long FIVE_MINUTES = Duration.ofMinutes(5).toMillis();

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
        long before = System.currentTimeMillis();

        addToCart(session);
        mockMvc.perform(get("/cart").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_items.length()").value(1));

        Mockito.verify(customerRepository, Mockito.times(1)).findByEmail(email);
        Assertions.assertEquals(1, cartQuantityOf(email), "the first request filled the login's own cart");
        Assertions.assertEquals(Map.of(attribute(email), idOf(email)), rememberedIds(session));
        long readAt = rememberedReadAt(session, email);
        Assertions.assertTrue(before <= readAt && readAt <= System.currentTimeMillis(),
                "the stored session holds the time of the first request's read: " + readAt);
    }


    /**
     * A database restored or recreated under a live session (the h2 profile's is new at every start, while the
     * sessions stay in Redis): the row whose id the session remembers becomes another login's, and the session's own
     * login has no row, then another one. The session answers from what it remembers for 5 minutes after its last
     * read, the window the Javadoc of getCustomerIdByEmail states, and from the database after that.
     */
    @Test
    void aSessionWhoseLoginChangedRowsInTheDatabase_shouldGetTheDatabasesAnswerOnceItsIdIsFiveMinutesOld()
            throws Exception {
        String email = signUp();
        String other = signUp();
        Cookie session = login(email, null);
        addToCart(session);
        Long remembered = idOf(email);
        Long otherId = idOf(other);
        Assertions.assertEquals(Map.of(attribute(email), remembered), rememberedIds(session));

        // The remembered row becomes another login's, which leaves the session's login without a row. authorities
        // references customers by email; the session holds its roles and reads no row there.
        jdbcTemplate.update("DELETE FROM authorities WHERE email IN (?, ?)", email, other);
        String moved = "moved-" + email;
        jdbcTemplate.update("UPDATE customers SET email = ? WHERE id = ?", moved, remembered);

        // Less than 5 minutes after its last read, the session still answers from the row it remembers.
        mockMvc.perform(get("/cart").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_items.length()").value(1));

        // 5 minutes after it, the database answers every request.
        rememberReadAt(sessionRepository, session, email, System.currentTimeMillis() - FIVE_MINUTES);
        for (int request = 0; request < 2; request++) {
            mockMvc.perform(get("/cart").cookie(session))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("NOT_FOUND"))
                    .andExpect(jsonPath("$.message").value("Customer not found"));
        }
        Assertions.assertNull(storedSession(session).getAttribute(readAtAttribute(email)),
                "the refused id keeps no time that could vouch for it later");

        // The login gets a row again, another one than the session remembers.
        jdbcTemplate.update("UPDATE customers SET email = ? WHERE id = ?", email, otherId);
        long before = System.currentTimeMillis();
        mockMvc.perform(get("/cart").cookie(session))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.order_items.length()").value(0));
        addToCart(session);

        Assertions.assertEquals(1, cartQuantityOf(moved), "the cart of the remembered row is as the session left it");
        Assertions.assertEquals(1, cartQuantityOf(email), "the login's new row got the line");
        Assertions.assertEquals(Map.of(attribute(email), otherId), rememberedIds(session));
        long readAt = rememberedReadAt(session, email);
        Assertions.assertTrue(before <= readAt, "the session remembers the new id from its own read: " + readAt);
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


    private static String readAtAttribute(String email) {
        return CustomerService.CUSTOMER_ID_READ_AT_ATTRIBUTE_PREFIX + email;
    }


    private static String sessionIdOf(Cookie sessionCookie) {
        return new String(Base64.getDecoder().decode(sessionCookie.getValue()), StandardCharsets.UTF_8);
    }


    private Session storedSession(Cookie sessionCookie) {
        Session session = sessionRepository.findById(sessionIdOf(sessionCookie));
        Assertions.assertNotNull(session, "the session is in the store");
        return session;
    }


    /**
     * The time at which, by the stored session of this cookie, the login's id was read from the database.
     */
    private long rememberedReadAt(Cookie sessionCookie, String email) {
        return Assertions.assertInstanceOf(
                Long.class, storedSession(sessionCookie).getAttribute(readAtAttribute(email)));
    }


    /**
     * Writes into the stored session of this cookie that the login's id was read from the database at {@code readAt}.
     * The application has no clock to turn, so a test ages what a session remembers this way.
     */
    private static <S extends Session> void rememberReadAt(
            SessionRepository<S> repository, Cookie sessionCookie, String email, long readAt) {
        S session = repository.findById(sessionIdOf(sessionCookie));
        Assertions.assertNotNull(session, "the session is in the store");
        session.setAttribute(readAtAttribute(email), readAt);
        repository.save(session);
    }


    /**
     * The customer ids in the stored session of this cookie, by attribute name.
     */
    private Map<String, Object> rememberedIds(Cookie sessionCookie) {
        Session session = storedSession(sessionCookie);
        Map<String, Object> ids = new TreeMap<>();
        for (String name : session.getAttributeNames()) {
            if (name.startsWith(CustomerService.CUSTOMER_ID_ATTRIBUTE_PREFIX)) {
                ids.put(name, session.getAttribute(name));
            }
        }
        return ids;
    }
}
