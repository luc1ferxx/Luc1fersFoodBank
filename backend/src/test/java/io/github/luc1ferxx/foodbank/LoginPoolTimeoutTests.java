package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.service.CustomerService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpHeaders;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.provisioning.UserDetailsManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;


import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLTransientConnectionException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;


import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


/**
 * A login that gets no pooled connection within connection-timeout, from a pool of one connection with a 250 ms
 * timeout: it is answered like a login that waited out a lock (StockPostgresIntegrationTests), 503 with Retry-After
 * and no session, and counts no failed attempt, a right and a wrong password alike, whether the account lookup or the
 * login's own update found the pool empty. Nothing else here holds a connection: Kafka and the background jobs are
 * off, the outbox and overdue-work gauges borrow it for a few short reads every 15 and 30 s, and sessions live in the
 * MockMvc session instead of Redis.
 */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=" +
                "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration",
        "spring.datasource.hikari.maximum-pool-size=1",
        "spring.datasource.hikari.connection-timeout=250"
})
@AutoConfigureMockMvc
@ActiveProfiles("h2")
class LoginPoolTimeoutTests {

    private static final String PASSWORD = "demo123";

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.cache.type", () -> "none");
        registry.add("app.kafka.enabled", () -> "false");
        registry.add("app.outbox.publisher-enabled", () -> "false");
        registry.add("app.cleanup.enabled", () -> "false");
        registry.add("app.partitions.maintenance-enabled", () -> "false");
        registry.add("app.security.rate-limit.enabled", () -> "false");
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private DataSource dataSource;

    /**
     * The real account lookup, which a test makes fail, or follow with taking the pool's only connection.
     */
    @MockitoSpyBean
    private UserDetailsManager users;

    /**
     * The real service, whose login updates a test makes fail for a reason other than the database.
     */
    @MockitoSpyBean
    private CustomerService customerService;


    /**
     * The test holds the pool's only connection, so the account lookup gets none. The failure handler used to go on
     * to count a failed attempt, whose transaction could not begin either, and that exception escaped the security
     * filter chain.
     */
    @Test
    void aLoginWhileThePoolHasNoConnectionToGive_shouldGet503AndCountNothing() throws Exception {
        String member = signUp("pool-empty-");
        try (Connection ignored = dataSource.getConnection()) {
            for (String password : List.of(PASSWORD, "wrong")) {
                assertDatabaseBusy(login(member, password), password);
            }
        }

        Assertions.assertEquals(0, failedAttempts(member));
        login(member, PASSWORD).andExpect(status().isOk());
    }


    /**
     * The lookup fails as a pool timeout makes it fail, and a connection is free again for the update that counts a
     * failed attempt. A right password used to be counted and answered 401 "Invalid email or password"; five in a
     * row locked the account.
     */
    @Test
    void aLoginWhoseLookupTimedOutOnThePool_shouldCountNoFailedAttempt() throws Exception {
        String member = signUp("pool-lookup-");
        Mockito.doThrow(new CannotGetJdbcConnectionException("Failed to obtain JDBC Connection",
                        new SQLTransientConnectionException(
                                "onlineorder-db - Connection is not available, request timed out after 250ms.")))
                .doCallRealMethod()
                .when(users).loadUserByUsername(member);

        assertDatabaseBusy(login(member, PASSWORD), PASSWORD);

        Assertions.assertEquals(0, failedAttempts(member));
        login(member, PASSWORD).andExpect(status().isOk());
    }


    /**
     * The lookup gets its connection, then the pool's only one is taken before the login's own update, so recording
     * a right password's login and counting a wrong one's both fail to begin their transaction. Nothing is written.
     */
    @Test
    void aLoginWhoseOwnUpdateGetsNoConnection_shouldGet503AndChangeNothing() throws Exception {
        String member = signUp("pool-update-");
        for (String password : List.of(PASSWORD, "wrong")) {
            AtomicReference<Connection> held = new AtomicReference<>();
            Mockito.doAnswer(invocation -> {
                        Object user = invocation.callRealMethod();
                        held.set(dataSource.getConnection());
                        return user;
                    })
                    .doCallRealMethod()
                    .when(users).loadUserByUsername(member);
            try {
                assertDatabaseBusy(login(member, password), password);
            } finally {
                if (held.get() != null) {
                    held.get().close();
                }
            }
        }

        Assertions.assertEquals(0, failedAttempts(member));
        Assertions.assertNull(jdbcTemplate.queryForObject(
                "SELECT last_login_at FROM customers WHERE email = ?", LocalDateTime.class, member));
        login(member, PASSWORD).andExpect(status().isOk());
    }


    /**
     * With read replicas on, as in staging and prod, the lazy connection proxy takes a pooled connection only at the
     * first statement, so a pool timeout reaches the lookup and both updates as TransientDataAccessResourceException
     * over Hikari's exception (docs/operations.md section 1). Only that cause makes it a busy database.
     */
    @Test
    void aLoginThatTimesOutOnThePoolBehindTheReplicaRouting_shouldGet503AndCountNothing() throws Exception {
        String member = signUp("pool-replica-");
        TransientDataAccessResourceException poolTimeout = new TransientDataAccessResourceException(
                "PreparedStatementCallback; SQL [...]",
                new SQLTransientConnectionException(
                        "onlineorder-db - Connection is not available, request timed out after 250ms."));
        Mockito.doThrow(poolTimeout).doCallRealMethod().when(users).loadUserByUsername(member);
        assertDatabaseBusy(login(member, PASSWORD), PASSWORD);

        CustomerService target = AopTestUtils.getUltimateTargetObject(customerService);
        Mockito.doThrow(poolTimeout).when(target).recordSuccessfulLogin(member);
        Mockito.doThrow(poolTimeout).when(target).recordFailedLoginAttempt(member);
        for (String password : List.of(PASSWORD, "wrong")) {
            assertDatabaseBusy(login(member, password), password);
        }

        Assertions.assertEquals(0, failedAttempts(member));
    }


    /**
     * An update that fails for another reason is not a busy database: the exception escapes the security filter
     * chain as before (a 500 on a server), instead of becoming a 503.
     */
    @Test
    void aLoginWhoseOwnUpdateFailsOtherwise_shouldNotBeAnswered503() {
        String member = signUp("update-fault-");
        IllegalStateException fault = new IllegalStateException("not a busy database");
        CustomerService target = AopTestUtils.getUltimateTargetObject(customerService);
        Mockito.doThrow(fault).when(target).recordSuccessfulLogin(member);
        Mockito.doThrow(fault).when(target).recordFailedLoginAttempt(member);

        for (String password : List.of(PASSWORD, "wrong")) {
            Assertions.assertSame(fault, Assertions.assertThrows(IllegalStateException.class,
                    () -> login(member, password)), password);
        }
    }


    /**
     * The 503 of a busy database, with its Retry-After, and no session.
     */
    private static void assertDatabaseBusy(ResultActions login, String password) throws Exception {
        login.andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("Service temporarily unavailable, please retry"));
        Assertions.assertNull(login.andReturn().getRequest().getSession(false),
                "a login answered 503 must not create a session (password " + password + ")");
    }


    private String signUp(String prefix) {
        String email = prefix + System.nanoTime() + "@example.com";
        customerService.signUp(email, PASSWORD, "Pool", "Timeout");
        return email;
    }


    private ResultActions login(String email, String password) throws Exception {
        return mockMvc.perform(post("/login").param("username", email).param("password", password));
    }


    private int failedAttempts(String email) {
        return jdbcTemplate.queryForObject(
                "SELECT failed_login_attempts FROM customers WHERE email = ?", Integer.class, email);
    }
}
