package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.exception.PasswordHashingBusyException;
import io.github.luc1ferxx.foodbank.service.CustomerService;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;
import org.mockito.stubbing.Answer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AuthenticationProvider;
import org.springframework.security.authentication.ProviderManager;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.UserDetailsManager;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.support.TransactionSynchronizationManager;


import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.RejectedExecutionException;


import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;


/**
 * The login and the signup around the password encoder bean (OffCarrierPasswordEncoder, whose own tests cover its
 * threads and its queue). A test makes the bean refuse a hash or a check as the encoder does while every
 * password-hash thread is taken: the login is answered like one that found the database busy (LoginPoolTimeoutTests),
 * 503 with Retry-After and no session, and counts no failed attempt, whatever the email and the password, a locked
 * or a disabled account's too; the signup gets the same 503 and writes nothing. A signup also hashes before its
 * transaction begins, and a login's check runs on one of the bean's password-hash threads. Nothing here needs
 * Docker: Kafka and the background jobs are off, and sessions live in the MockMvc session instead of Redis.
 */
@SpringBootTest(properties = {
        "spring.autoconfigure.exclude=" +
                "org.springframework.boot.session.autoconfigure.SessionAutoConfiguration," +
                "org.springframework.boot.session.data.redis.autoconfigure.SessionDataRedisAutoConfiguration"
})
@AutoConfigureMockMvc
@ActiveProfiles("h2")
class PasswordHashingIntegrationTests {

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
    private AuthenticationConfiguration authenticationConfiguration;

    /**
     * The real encoder, which a test makes refuse a hash or a check, or watches while it hashes.
     */
    @MockitoSpyBean
    private PasswordEncoder passwordEncoder;

    /**
     * The real account lookup, which a test makes fail as the encoder does.
     */
    @MockitoSpyBean
    private UserDetailsManager users;

    /**
     * The real service, whose count of a failed attempt a refused check must not reach.
     */
    @MockitoSpyBean
    private CustomerService customerService;


    /**
     * A real login through the real bean, which must check the password on its password-hash threads and never on
     * the request's own. The bean builds the encoder it wraps itself, out of the test's reach, so the test watches the
     * password instead: the login's, in a CharSequence that notes every thread that reads it. A check reads the
     * password on the thread that hashes it.
     */
    @Test
    void aLogin_shouldCheckThePasswordOnAPasswordHashThread() throws Exception {
        String member = signUp("hash-thread-");
        List<Thread> readOn = new CopyOnWriteArrayList<>();
        CharSequence watched = Mockito.mock(CharSequence.class, read -> {
            readOn.add(Thread.currentThread());
            return read.getMethod().invoke(PASSWORD, read.getArguments());
        });
        // The login passes a String and the stub answers only for one, so the watched password gets the real check.
        Mockito.doAnswer(check -> passwordEncoder.matches(watched, check.getArgument(1)))
                .when(passwordEncoder).matches(Mockito.any(String.class), Mockito.any());

        login(member, PASSWORD).andExpect(status().isOk());

        Assertions.assertFalse(readOn.isEmpty(), "the login checked no password");
        for (Thread thread : readOn) {
            Assertions.assertTrue(thread.getName().startsWith("password-hash-"), thread::getName);
        }
    }


    /**
     * The account is one failed attempt short of its lock: a check that was refused, of a right or a wrong password,
     * must not be the fifth.
     */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aLogin_whileHashingIsBusy_shouldGet503AndCountNoFailedAttempt(CapturedOutput output) throws Exception {
        String member = signUp("hash-busy-");
        jdbcTemplate.update("UPDATE customers SET failed_login_attempts = 4 WHERE email = ?", member);

        for (String password : List.of(PASSWORD, "wrong")) {
            Mockito.doThrow(busy()).doCallRealMethod()
                    .when(passwordEncoder).matches(Mockito.any(), Mockito.any());
            assertBusy(login(member, password), password);
        }

        Map<String, Object> account = jdbcTemplate.queryForMap(
                "SELECT failed_login_attempts, locked_until, last_login_at FROM customers WHERE email = ?", member);
        Assertions.assertEquals(4, ((Number) account.get("failed_login_attempts")).intValue());
        Assertions.assertNull(account.get("locked_until"));
        Assertions.assertNull(account.get("last_login_at"));
        assertNoFailedAttemptCounted();
        Assertions.assertTrue(
                output.getOut().contains("Password hashing busy, answered 503: POST /login"), output.getOut());
        Assertions.assertFalse(output.getOut().contains("Database busy"), output.getOut());
        login(member, PASSWORD).andExpect(status().isOk());
    }


    /**
     * A locked and a disabled account get that same 503, a right and a wrong password alike: a 401 would tell them
     * from every other account while hashing is busy. It holds because Spring Security 7 checks the password of an
     * account it is about to refuse as well, so that it answers no faster, and swallows only an
     * AuthenticationException of that check. Their rows stay as they were, and once a hash thread is free both are
     * refused as before.
     */
    @Test
    void aLockedOrDisabledLogin_whileHashingIsBusy_shouldGetTheSame503AndChangeNothing() throws Exception {
        String locked = signUp("hash-locked-");
        String disabled = signUp("hash-disabled-");
        jdbcTemplate.update("UPDATE customers SET failed_login_attempts = 5, locked_until = ? WHERE email = ?",
                LocalDateTime.now().plusMinutes(15), locked);
        jdbcTemplate.update("UPDATE customers SET enabled = FALSE WHERE email = ?", disabled);
        Map<String, Object> lockedRow = row(locked);
        Map<String, Object> disabledRow = row(disabled);
        Mockito.doThrow(busy()).when(passwordEncoder).matches(Mockito.any(), Mockito.any());

        for (String account : List.of(locked, disabled)) {
            for (String password : List.of(PASSWORD, "wrong")) {
                assertBusy(login(account, password), password);
            }
        }

        Assertions.assertEquals(lockedRow, row(locked));
        Assertions.assertEquals(disabledRow, row(disabled));
        assertNoFailedAttemptCounted();
        // Both were accounts the login refuses, not ordinary ones: their right password is a 401 once it is checked.
        Mockito.doCallRealMethod().when(passwordEncoder).matches(Mockito.any(), Mockito.any());
        for (String account : List.of(locked, disabled)) {
            login(account, PASSWORD).andExpect(status().isUnauthorized());
        }
    }


    /**
     * Spring Security checks the password of an unknown email too, against a dummy hash, so that it answers no faster
     * than for a known one. That check is refused like any other, and the login must not go on to count a failed
     * attempt.
     */
    @Test
    void aLoginForAnUnknownEmail_whileHashingIsBusy_shouldGet503AndCountNothing() throws Exception {
        String unknown = "hash-nobody-" + System.nanoTime() + "@example.com";
        Mockito.doThrow(busy()).when(passwordEncoder).matches(Mockito.any(), Mockito.any());

        assertBusy(login(unknown, PASSWORD), PASSWORD);

        Mockito.verify(passwordEncoder).matches(Mockito.eq(PASSWORD), Mockito.startsWith("{bcrypt}"));
        assertNoFailedAttemptCounted();
    }


    /**
     * At its first login Spring Security hashes that dummy password, before it looks the account up, so on an
     * application that starts into a burst of logins this hash is refused as well, whatever the email.
     */
    @Test
    void theFirstLoginAfterAStart_whileHashingIsBusy_shouldGet503AndCountNothing() throws Exception {
        String member = signUp("hash-first-");
        forgetTheDummyHash();
        Mockito.doThrow(busy()).doCallRealMethod().when(passwordEncoder).encode(Mockito.any());

        assertBusy(login(member, PASSWORD), PASSWORD);

        Mockito.verify(passwordEncoder, Mockito.never()).matches(Mockito.any(), Mockito.any());
        Assertions.assertEquals(0, failedAttempts(member));
        assertNoFailedAttemptCounted();
        login(member, PASSWORD).andExpect(status().isOk());
    }


    /**
     * Spring Security lets the encoder's exception through as it is from the checks above. One it met inside the
     * account lookup it would wrap in InternalAuthenticationServiceException, as it wraps a busy database's
     * (LoginPoolTimeoutTests): the cause decides all the same.
     */
    @Test
    void aRefusedCheckThatSpringSecurityWrapped_shouldGet503AndCountNoFailedAttempt() throws Exception {
        String member = signUp("hash-wrapped-");
        Mockito.doThrow(busy()).doCallRealMethod().when(users).loadUserByUsername(member);

        assertBusy(login(member, PASSWORD), PASSWORD);

        Assertions.assertEquals(0, failedAttempts(member));
        assertNoFailedAttemptCounted();
        login(member, PASSWORD).andExpect(status().isOk());
    }


    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void aSignup_whileHashingIsBusy_shouldGet503AndCreateNoAccount(CapturedOutput output) throws Exception {
        String email = "hash-signup-busy-" + System.nanoTime() + "@example.com";
        Mockito.doThrow(busy()).when(passwordEncoder).encode(Mockito.any());

        assertBusy(signUpRequest(email), PASSWORD);

        Assertions.assertEquals(0, accounts(email));
        Assertions.assertTrue(
                output.getOut().contains("Password hashing busy, answered 503: POST /signup"), output.getOut());
    }


    /**
     * The hash waits for a password-hash thread, behind other hashes: inside the signup's transaction it would keep
     * a pooled connection all that time.
     */
    @Test
    void aSignup_shouldHashBeforeItsTransactionBegins_andCreateTheLoginAndItsCart() throws Exception {
        String email = "hash-signup-" + System.nanoTime() + "@example.com";
        List<Boolean> inATransactionWhileHashing = watchTheHash();

        signUpRequest(email).andExpect(status().isCreated());

        Assertions.assertEquals(List.of(false), inATransactionWhileHashing);
        Map<String, Object> login = jdbcTemplate.queryForMap(
                "SELECT id, password, first_name, last_name FROM customers WHERE email = ?", email);
        Assertions.assertTrue(login.get("password").toString().startsWith("{bcrypt}"), "a BCrypt hash is stored");
        Assertions.assertEquals("Hash", login.get("first_name"));
        Assertions.assertEquals("Signup", login.get("last_name"));
        Assertions.assertEquals(List.of("ROLE_USER"), jdbcTemplate.queryForList(
                "SELECT authority FROM authorities WHERE email = ?", String.class, email));
        Assertions.assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM carts WHERE customer_id = ? AND total_price = 0", Integer.class, login.get("id")));
        login(email, PASSWORD).andExpect(status().isOk());
    }


    @Test
    void aSignupWithATakenEmail_shouldStillBe409AndLeaveTheAccountAsItWas() throws Exception {
        String email = signUp("hash-taken-");
        String storedHash = storedHash(email);
        List<Boolean> inATransactionWhileHashing = watchTheHash();

        signUpRequest(email)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CONFLICT"))
                .andExpect(jsonPath("$.message").value("Email already exists"));

        Assertions.assertEquals(List.of(false), inATransactionWhileHashing);
        Assertions.assertEquals(1, accounts(email));
        Assertions.assertEquals(storedHash, storedHash(email));
    }


    /**
     * A login's check waits for a password-hash thread the same way, and no transaction is open around it either.
     */
    @Test
    void aLogin_shouldCheckThePasswordInNoTransaction() throws Exception {
        String member = signUp("hash-login-");
        List<Boolean> inATransactionWhileHashing = watchTheHash();

        login(member, PASSWORD).andExpect(status().isOk());

        Assertions.assertFalse(inATransactionWhileHashing.isEmpty(), "the login checked no password");
        Assertions.assertFalse(inATransactionWhileHashing.contains(true), inATransactionWhileHashing::toString);
    }


    /**
     * What the encoder throws when its queue is full.
     */
    private static PasswordHashingBusyException busy() {
        return new PasswordHashingBusyException(
                "No password-hash thread is free and their queue is full", new RejectedExecutionException());
    }


    /**
     * The 503 of a busy database, with its Retry-After, and no session.
     */
    private static void assertBusy(ResultActions request, String password) throws Exception {
        request.andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"))
                .andExpect(jsonPath("$.code").value("SERVICE_UNAVAILABLE"))
                .andExpect(jsonPath("$.message").value("Service temporarily unavailable, please retry"));
        Assertions.assertNull(request.andReturn().getRequest().getSession(false),
                "a request answered 503 must not create a session (password " + password + ")");
    }


    private void assertNoFailedAttemptCounted() {
        CustomerService target = AopTestUtils.getUltimateTargetObject(customerService);
        Mockito.verify(target, Mockito.never()).recordFailedLoginAttempt(Mockito.any());
    }


    /**
     * As after a start: setting its encoder again makes the provider drop the dummy hash it keeps from its first
     * login.
     */
    private void forgetTheDummyHash() throws Exception {
        ProviderManager passwordCheck = (ProviderManager) authenticationConfiguration.getAuthenticationManager();
        for (AuthenticationProvider provider : passwordCheck.getProviders()) {
            if (provider instanceof DaoAuthenticationProvider dao) {
                dao.setPasswordEncoder(passwordEncoder);
            }
        }
    }


    /**
     * @return whether a transaction was open on the request's thread, once for every hash and check from now on
     */
    private List<Boolean> watchTheHash() {
        List<Boolean> inATransaction = new ArrayList<>();
        Answer<Object> watch = hash -> {
            inATransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            return hash.callRealMethod();
        };
        Mockito.doAnswer(watch).when(passwordEncoder).encode(Mockito.any());
        Mockito.doAnswer(watch).when(passwordEncoder).matches(Mockito.any(), Mockito.any());
        return inATransaction;
    }


    private String signUp(String prefix) {
        String email = prefix + System.nanoTime() + "@example.com";
        customerService.signUp(email, PASSWORD, "Hash", "Signup");
        return email;
    }


    private ResultActions signUpRequest(String email) throws Exception {
        return mockMvc.perform(post("/signup")
                .contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"email": "%s", "password": "%s", "first_name": "Hash", "last_name": "Signup"}
                        """.formatted(email, PASSWORD)));
    }


    private ResultActions login(String email, String password) throws Exception {
        return mockMvc.perform(post("/login").param("username", email).param("password", password));
    }


    private int failedAttempts(String email) {
        return jdbcTemplate.queryForObject(
                "SELECT failed_login_attempts FROM customers WHERE email = ?", Integer.class, email);
    }


    private int accounts(String email) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM customers WHERE email = ?", Integer.class, email);
    }


    private String storedHash(String email) {
        return jdbcTemplate.queryForObject("SELECT password FROM customers WHERE email = ?", String.class, email);
    }


    /**
     * @return every column of the account, updated_at included, which any update of the row moves
     */
    private Map<String, Object> row(String email) {
        return jdbcTemplate.queryForMap("SELECT * FROM customers WHERE email = ?", email);
    }
}
