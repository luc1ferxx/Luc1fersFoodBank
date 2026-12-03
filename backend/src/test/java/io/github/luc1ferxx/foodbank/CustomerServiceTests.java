package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.entity.CartEntity;
import io.github.luc1ferxx.foodbank.entity.CustomerEntity;
import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.exception.ResourceNotFoundException;
import io.github.luc1ferxx.foodbank.repository.CartRepository;
import io.github.luc1ferxx.foodbank.repository.CustomerRepository;
import io.github.luc1ferxx.foodbank.service.CustomerService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.UserDetailsManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;


import java.math.BigDecimal;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;


@ExtendWith(MockitoExtension.class)
class CustomerServiceTests {

    @Mock
    private CartRepository cartRepository;

    @Mock
    private CustomerRepository customerRepository;

    @Mock
    private UserDetailsManager userDetailsManager;

    @Mock
    private PasswordEncoder passwordEncoder;

    /**
     * Begins, commits and rolls back nothing: the service's TransactionTemplate runs its work inline.
     */
    @Mock
    private PlatformTransactionManager transactionManager;

    private CustomerService customerService;

    /**
     * How long a session answers with the customer id it remembers. Stated here and not read from the service, whose
     * Javadoc names the 5 minutes: a limit that moves away from them fails here.
     */
    private static final long FIVE_MINUTES = Duration.ofMinutes(5).toMillis();


    @BeforeEach
    void setup() {
        Mockito.lenient().when(passwordEncoder.encode(Mockito.anyString())).thenReturn("encoded-password");
        customerService = new CustomerService(
                cartRepository,
                customerRepository,
                passwordEncoder,
                userDetailsManager,
                transactionManager
        );
    }


    @Test
    void signUp_shouldCreateCustomerAndCart() {
        CustomerEntity customer = new CustomerEntity(
                7L,
                "user@example.com",
                "password",
                true,
                "Ada",
                "Lovelace",
                "ACTIVE",
                true,
                0,
                null,
                null,
                null,
                null
        );
        Mockito.when(customerRepository.findByEmail("user@example.com")).thenReturn(customer);

        customerService.signUp("User@Example.com", "password", "Ada", "Lovelace");

        Mockito.verify(userDetailsManager).createUser(Mockito.argThat(userDetails ->
                userDetails.getUsername().equals("user@example.com")
        ));
        Mockito.verify(customerRepository).updateNameByEmail("user@example.com", "Ada", "Lovelace");
        Mockito.verify(cartRepository).save(new CartEntity(null, 7L, new BigDecimal("0.00"), "USD"));
        // The hash waits for a password-hash thread: it is done before the transaction, and its connection, begin.
        InOrder order = Mockito.inOrder(passwordEncoder, transactionManager, userDetailsManager);
        order.verify(passwordEncoder).encode("password");
        order.verify(transactionManager).getTransaction(Mockito.any());
        order.verify(userDetailsManager).createUser(Mockito.any());
        order.verify(transactionManager).commit(Mockito.any());
    }


    @Test
    void signUp_whenEmailAlreadyExists_shouldThrowConflict() {
        Mockito.doThrow(new DataIntegrityViolationException("duplicate"))
                .when(userDetailsManager)
                .createUser(Mockito.any());

        Assertions.assertThrows(ConflictException.class, () ->
                customerService.signUp("user@example.com", "password", "Ada", "Lovelace")
        );

        Mockito.verifyNoInteractions(cartRepository);
        Mockito.verify(transactionManager).rollback(Mockito.any());
        Mockito.verify(transactionManager, Mockito.never()).commit(Mockito.any());
    }


    /**
     * Only the login's insert can find the email taken. A name PostgreSQL refuses (a NUL: SQL state 22021, which
     * Spring translates to DataIntegrityViolationException) was answered 409 "Email already exists".
     */
    @Test
    void signUp_whenAStepAfterTheInsertFails_shouldNotAnswerThatTheEmailExists() {
        DataIntegrityViolationException refused = new DataIntegrityViolationException("invalid byte sequence");
        Mockito.doThrow(refused)
                .when(customerRepository)
                .updateNameByEmail(Mockito.anyString(), Mockito.any(), Mockito.any());

        Assertions.assertSame(refused, Assertions.assertThrows(DataIntegrityViolationException.class, () ->
                customerService.signUp("user@example.com", "password", "Ada", "Lovelace")
        ));

        Mockito.verifyNoInteractions(cartRepository);
    }


    @Test
    void createStaffLogin_shouldCreateAnEncodedLoginWithOnlyTheStaffRoleAndNoCart() {
        CustomerEntity login = new CustomerEntity(
                9L, "rider@example.com", "encoded-password", true, "Dana", "Rider", "ACTIVE", true, 0,
                null, null, null, null);
        Mockito.when(customerRepository.findByEmail("rider@example.com")).thenReturn(login);

        CustomerEntity created = customerService.createStaffLogin(" Rider@Example.com ", "secret", "Dana", "Rider", "RIDER");

        Assertions.assertEquals(9L, created.id());
        Mockito.verify(customerRepository).countByEmailIgnoreCase("rider@example.com");
        Mockito.verify(userDetailsManager).createUser(Mockito.argThat(userDetails ->
                userDetails.getUsername().equals("rider@example.com")
                        && userDetails.getPassword().equals("encoded-password")
                        && userDetails.getAuthorities().size() == 1
                        && userDetails.getAuthorities().iterator().next().getAuthority().equals("ROLE_RIDER")
        ));
        Mockito.verify(customerRepository).updateNameByEmail("rider@example.com", "Dana", "Rider");
        Mockito.verifyNoInteractions(cartRepository);
    }


    @Test
    void createStaffLogin_whenTheEmailIsTaken_shouldConflictWithEmailAlreadyRegistered() {
        Mockito.when(customerRepository.countByEmailIgnoreCase("taken@example.com")).thenReturn(1L, 0L);
        Mockito.doThrow(new DataIntegrityViolationException("duplicate"))
                .when(userDetailsManager)
                .createUser(Mockito.any());

        // Found by the check, and lost to a concurrent registration after the check.
        for (int attempt = 0; attempt < 2; attempt++) {
            ConflictException conflict = Assertions.assertThrows(ConflictException.class, () ->
                    customerService.createStaffLogin("taken@example.com", "secret", null, null, "MERCHANT"));
            Assertions.assertEquals(CustomerService.EMAIL_ALREADY_REGISTERED, conflict.getCode());
        }
        Mockito.verify(userDetailsManager, Mockito.times(1)).createUser(Mockito.any());
        Mockito.verify(customerRepository, Mockito.never())
                .updateNameByEmail(Mockito.anyString(), Mockito.any(), Mockito.any());
    }


    @AfterEach
    void unbindRequest() {
        RequestContextHolder.resetRequestAttributes();
    }


    @Test
    void getCustomerIdByEmail_shouldReadTheCustomerOnceAndThenAnswerFromTheSession() {
        MockHttpSession session = new MockHttpSession();
        bind(requestWith(session));
        Mockito.when(customerRepository.findByEmail("user@example.com")).thenReturn(customer(7L, "user@example.com"));
        long before = System.currentTimeMillis();

        Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("User@Example.com"));
        // The session's next request, possibly on another instance.
        bind(requestWith(session));
        Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("user@example.com"));

        Mockito.verify(customerRepository, Mockito.times(1)).findByEmail("user@example.com");
        Assertions.assertEquals(
                Set.of(attribute("user@example.com"), readAtAttribute("user@example.com")),
                Set.copyOf(Collections.list(session.getAttributeNames()))
        );
        Assertions.assertEquals(7L, session.getAttribute(attribute("user@example.com")));
        assertReadAtBetween(before, System.currentTimeMillis(), session, "the first request's read");
    }


    /**
     * Less than 5 minutes away in either direction: the clock of the pod that wrote the time may run ahead of this
     * one's.
     */
    @Test
    void getCustomerIdByEmail_shouldAnswerFromTheSessionWhileItsIdWasReadLessThanFiveMinutesAway() {
        long now = System.currentTimeMillis();
        long oneMinute = Duration.ofMinutes(1).toMillis();
        for (long readAt : new long[] {now - FIVE_MINUTES + oneMinute, now + FIVE_MINUTES - oneMinute}) {
            MockHttpSession session = new MockHttpSession();
            session.setAttribute(attribute("user@example.com"), 7L);
            session.setAttribute(readAtAttribute("user@example.com"), readAt);
            bind(requestWith(session));

            Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("user@example.com"));

            Assertions.assertEquals(readAt, session.getAttribute(readAtAttribute("user@example.com")));
        }
        Mockito.verifyNoInteractions(customerRepository);
    }


    /**
     * The session's answer is taken only from a {@code Long} id with a {@code Long} time less than 5 minutes away.
     * Every other session reads the customer and stores the id and the time of this read.
     */
    @Test
    void getCustomerIdByEmail_shouldReadTheCustomerAgainWhenWhatTheSessionRemembersIsNotTrusted() {
        long now = System.currentTimeMillis();
        Mockito.when(customerRepository.findByEmail("user@example.com")).thenReturn(customer(7L, "user@example.com"));
        Map<String, Object[]> untrusted = new LinkedHashMap<>();
        untrusted.put("an id read 5 minutes ago", new Object[] {9L, now - FIVE_MINUTES});
        untrusted.put("an id read an hour ago", new Object[] {9L, now - 12 * FIVE_MINUTES});
        // No session of production has an id without its time; a test's may.
        untrusted.put("an id without a time", new Object[] {9L, null});
        untrusted.put("a time that is not a Long", new Object[] {9L, (double) now});
        // Written by a pod whose clock runs an hour ahead of this one's.
        untrusted.put("a time an hour ahead", new Object[] {9L, now + 12 * FIVE_MINUTES});
        untrusted.put("a time whose distance overflows a long", new Object[] {9L, Long.MIN_VALUE});
        untrusted.put("an id that is not a Long", new Object[] {9, now});
        untrusted.put("a time without an id", new Object[] {null, now});

        untrusted.forEach((remembered, attributes) -> {
            MockHttpSession session = new MockHttpSession();
            session.setAttribute(attribute("user@example.com"), attributes[0]);
            session.setAttribute(readAtAttribute("user@example.com"), attributes[1]);
            bind(requestWith(session));
            long before = System.currentTimeMillis();

            Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("user@example.com"), remembered);

            Assertions.assertEquals(7L, session.getAttribute(attribute("user@example.com")), remembered);
            assertReadAtBetween(before, System.currentTimeMillis(), session, remembered);
        });
        Mockito.verify(customerRepository, Mockito.times(untrusted.size())).findByEmail("user@example.com");
    }


    /**
     * The customer is gone from the database (restored or recreated under the session): once the id is 5 minutes old
     * the session's requests are answered as before the session remembered anything.
     */
    @Test
    void getCustomerIdByEmail_whenTheRememberedIdIsFiveMinutesOldAndTheCustomerIsGone_shouldBeNotFound() {
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(attribute("user@example.com"), 9L);
        session.setAttribute(readAtAttribute("user@example.com"), System.currentTimeMillis() - FIVE_MINUTES);
        bind(requestWith(session));

        for (int request = 0; request < 2; request++) {
            Assertions.assertThrows(ResourceNotFoundException.class, () ->
                    customerService.getCustomerIdByEmail("user@example.com")
            );
        }

        Mockito.verify(customerRepository, Mockito.times(2)).findByEmail("user@example.com");
    }


    /**
     * A time written by a clock running ahead comes within 5 minutes of this one's later. The request that found it
     * untrusted removes it, so it cannot then vouch for an id the database has just refused.
     */
    @Test
    void getCustomerIdByEmail_whenTheRememberedTimeIsNotTrustedAndTheCustomerIsGone_shouldKeepNoTime() {
        MockHttpSession session = new MockHttpSession();
        session.setAttribute(attribute("user@example.com"), 9L);
        session.setAttribute(readAtAttribute("user@example.com"), System.currentTimeMillis() + FIVE_MINUTES + 60_000);
        bind(requestWith(session));

        Assertions.assertThrows(ResourceNotFoundException.class, () ->
                customerService.getCustomerIdByEmail("user@example.com")
        );

        Assertions.assertNull(session.getAttribute(readAtAttribute("user@example.com")));
    }


    /**
     * A second login sent with the same session cookie inherits the first login's attributes (AppConfig migrates the
     * session), its remembered id among them.
     */
    @Test
    void getCustomerIdByEmail_shouldNotAnswerALoginWithTheIdAnotherLoginLeftInTheSession() {
        MockHttpSession session = new MockHttpSession();
        bind(requestWith(session));
        Mockito.when(customerRepository.findByEmail("first@example.com")).thenReturn(customer(7L, "first@example.com"));
        Mockito.when(customerRepository.findByEmail("second@example.com"))
                .thenReturn(customer(8L, "second@example.com"));

        Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("first@example.com"));
        Assertions.assertEquals(8L, customerService.getCustomerIdByEmail("second@example.com"));
        Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("first@example.com"));

        Assertions.assertEquals(7L, session.getAttribute(attribute("first@example.com")));
        Assertions.assertEquals(8L, session.getAttribute(attribute("second@example.com")));
    }


    @Test
    void getCustomerIdByEmail_withoutARequestOrASession_shouldLookTheCustomerUpAndCreateNoSession() {
        Mockito.when(customerRepository.findByEmail("user@example.com")).thenReturn(customer(7L, "user@example.com"));

        // No request on the thread: a Kafka listener, a poller.
        Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("user@example.com"));
        MockHttpServletRequest sessionless = new MockHttpServletRequest();
        bind(sessionless);
        Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("user@example.com"));

        Mockito.verify(customerRepository, Mockito.times(2)).findByEmail("user@example.com");
        Assertions.assertNull(sessionless.getSession(false));
    }


    @Test
    void getCustomerIdByEmail_whenTheSessionWasInvalidated_shouldLookTheCustomerUp() {
        Mockito.when(customerRepository.findByEmail("user@example.com")).thenReturn(customer(7L, "user@example.com"));
        // A logout in another request of the session, before this request reads the attribute.
        HttpSession invalidated = Mockito.mock(HttpSession.class);
        Mockito.when(invalidated.getAttribute(Mockito.anyString())).thenThrow(new IllegalStateException("invalidated"));
        bind(requestWith(invalidated));

        Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("user@example.com"));
        Mockito.verify(invalidated, Mockito.never()).setAttribute(Mockito.anyString(), Mockito.any());

        // The same between the read and the write.
        HttpSession invalidatedLater = Mockito.mock(HttpSession.class);
        Mockito.doThrow(new IllegalStateException("invalidated"))
                .when(invalidatedLater).setAttribute(Mockito.anyString(), Mockito.any());
        bind(requestWith(invalidatedLater));

        Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("user@example.com"));
        Mockito.verify(invalidatedLater).setAttribute(attribute("user@example.com"), 7L);
        // The id is written first: a time written without it would vouch for the id the session held before.
        Mockito.verify(invalidatedLater, Mockito.never())
                .setAttribute(Mockito.eq(readAtAttribute("user@example.com")), Mockito.any());
    }


    @Test
    void getCustomerIdByEmail_whenTheSessionStoreFails_shouldLookTheCustomerUp() {
        Mockito.when(customerRepository.findByEmail("user@example.com")).thenReturn(customer(7L, "user@example.com"));
        // Spring Session looks the session up in Redis on getSession(false); Redis is down or hung.
        HttpServletRequest request = Mockito.spy(new MockHttpServletRequest());
        Mockito.doThrow(new RuntimeException("Redis command timed out")).when(request).getSession(false);
        bind(request);

        Assertions.assertEquals(7L, customerService.getCustomerIdByEmail("user@example.com"));
    }


    @Test
    void getCustomerIdByEmail_whenNoCustomerHasTheEmail_shouldBeNotFoundAndRememberNothing() {
        MockHttpSession session = new MockHttpSession();
        bind(requestWith(session));

        Assertions.assertThrows(ResourceNotFoundException.class, () ->
                customerService.getCustomerIdByEmail("nobody@example.com")
        );

        Assertions.assertFalse(session.getAttributeNames().hasMoreElements());
    }


    private static String attribute(String email) {
        return CustomerService.CUSTOMER_ID_ATTRIBUTE_PREFIX + email;
    }


    private static String readAtAttribute(String email) {
        return CustomerService.CUSTOMER_ID_READ_AT_ATTRIBUTE_PREFIX + email;
    }


    /**
     * The session holds, as a {@code Long}, a time of user@example.com's read between the two clock readings.
     */
    private static void assertReadAtBetween(long from, long to, HttpSession session, String message) {
        long readAt = Assertions.assertInstanceOf(
                Long.class, session.getAttribute(readAtAttribute("user@example.com")), message);
        Assertions.assertTrue(from <= readAt && readAt <= to, message + ": " + from + " <= " + readAt + " <= " + to);
    }


    private static CustomerEntity customer(Long id, String email) {
        return new CustomerEntity(
                id, email, "password", true, "Ada", "Lovelace", "ACTIVE", true, 0, null, null, null, null);
    }


    private static MockHttpServletRequest requestWith(HttpSession session) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setSession(session);
        return request;
    }


    private static void bind(HttpServletRequest request) {
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }


    @Test
    void recordFailedLoginAttempt_shouldIncrementFailureCountAndLockAccountAtThreshold() {
        customerService.recordFailedLoginAttempt("user@example.com");

        Mockito.verify(customerRepository).recordFailedLoginAttempt(Mockito.eq("user@example.com"), Mockito.any(), Mockito.eq(5));
    }


    /**
     * No login holds a NUL, which PostgreSQL refuses in text (the update failed with SQL state 22021).
     */
    @Test
    void recordFailedLoginAttempt_whenTheEmailHoldsANul_shouldNotTouchTheRepository() {
        customerService.recordFailedLoginAttempt("ann\u0000x@example.com");

        Mockito.verifyNoInteractions(customerRepository);
    }


    /**
     * The form login checks the trimmed username, and the trim removes a NUL at either end: that login checked the
     * password of the account it names, so its failure counts towards that account's lockout.
     */
    @Test
    void recordFailedLoginAttempt_whenANulEndsTheEmail_shouldCountItForTheTrimmedEmail() {
        customerService.recordFailedLoginAttempt("User@Example.com\u0000");

        Mockito.verify(customerRepository).recordFailedLoginAttempt(Mockito.eq("user@example.com"), Mockito.any(), Mockito.eq(5));
    }


    @Test
    void recordSuccessfulLogin_shouldResetFailuresAndSetLastLoginTimestamp() {
        customerService.recordSuccessfulLogin("user@example.com");

        Mockito.verify(customerRepository).recordSuccessfulLogin(Mockito.eq("user@example.com"), Mockito.any());
    }
}
