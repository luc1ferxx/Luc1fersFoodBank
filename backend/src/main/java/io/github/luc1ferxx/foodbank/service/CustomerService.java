package io.github.luc1ferxx.foodbank.service;


import io.github.luc1ferxx.foodbank.entity.CartEntity;
import io.github.luc1ferxx.foodbank.entity.CustomerEntity;
import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.exception.ConflictException;
import io.github.luc1ferxx.foodbank.exception.ResourceNotFoundException;
import io.github.luc1ferxx.foodbank.money.Money;
import io.github.luc1ferxx.foodbank.repository.CartRepository;
import io.github.luc1ferxx.foodbank.repository.CustomerRepository;
import jakarta.servlet.http.HttpSession;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.UserDetailsManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.dao.DataIntegrityViolationException;


import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;


@Service
public class CustomerService {

    public static final String EMAIL_ALREADY_REGISTERED = "EMAIL_ALREADY_REGISTERED";

    private static final int LOGIN_LOCK_THRESHOLD = 5;
    private static final long LOGIN_LOCK_MINUTES = 15;

    // BCrypt's limit: Spring Security 7's BCryptPasswordEncoder throws IllegalArgumentException for a longer password.
    private static final int MAX_PASSWORD_BYTES = 72;


    private final CartRepository cartRepository;
    private final CustomerRepository customerRepository;
    private final PasswordEncoder passwordEncoder;
    private final UserDetailsManager userDetailsManager;
    private final TransactionTemplate transactionTemplate;


    public CustomerService(
            CartRepository cartRepository,
            CustomerRepository customerRepository,
            PasswordEncoder passwordEncoder,
            UserDetailsManager userDetailsManager,
            PlatformTransactionManager transactionManager) {
        this.cartRepository = cartRepository;
        this.customerRepository = customerRepository;
        this.passwordEncoder = passwordEncoder;
        this.userDetailsManager = userDetailsManager;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }


    /**
     * Hashes the password before its transaction begins, not inside it: the hash waits for a password-hash thread
     * (OffCarrierPasswordEncoder), behind up to about 2 s of other hashes, and a transaction would keep a pooled
     * connection all that time.
     */
    public void signUp(String email, String password, String firstName, String lastName) {
        String normalizedEmail = email.toLowerCase();
        UserDetails user = User.builder()
                .username(normalizedEmail)
                .password(encodePassword(password))
                .roles("USER")
                .build();
        transactionTemplate.executeWithoutResult(status -> {
            try {
                userDetailsManager.createUser(user);
            } catch (DataIntegrityViolationException ex) {
                // Only the login's insert can find the email taken: a failure after it is not answered as one.
                throw new ConflictException("Email already exists");
            }
            customerRepository.updateNameByEmail(normalizedEmail, firstName, lastName);

            CustomerEntity savedCustomer = customerRepository.findByEmail(normalizedEmail);
            if (savedCustomer == null) {
                throw new ConflictException("Unable to create customer profile");
            }
            Money emptyTotal = Money.zero(Money.LEGACY_CURRENCY);
            cartRepository.save(
                    new CartEntity(null, savedCustomer.id(), emptyTotal.amount(), emptyTotal.currencyCode()));
        });
    }


    /**
     * Creates a staff login (a merchant or a rider, provisioned by an admin) with the same password encoding and
     * lifecycle defaults as {@link #signUp}, but with {@code role} as its only authority and no cart. Runs in the
     * caller's transaction, so a failure of the caller's next step (binding the login to a restaurant or a rider)
     * removes the login again.
     *
     * @param role the role without its prefix, for example MERCHANT
     * @throws ConflictException EMAIL_ALREADY_REGISTERED when any login uses this email, in any letter case
     * @throws BadRequestException when the password is over 72 bytes in UTF-8, as for a signup
     */
    @Transactional
    public CustomerEntity createStaffLogin(String email, String password, String firstName, String lastName, String role) {
        String normalizedEmail = email.trim().toLowerCase();
        if (customerRepository.countByEmailIgnoreCase(normalizedEmail) > 0) {
            throw new ConflictException(EMAIL_ALREADY_REGISTERED, "Email is already registered");
        }
        UserDetails user = User.builder()
                .username(normalizedEmail)
                .password(encodePassword(password))
                .roles(role)
                .build();
        try {
            userDetailsManager.createUser(user);
        } catch (DataIntegrityViolationException ex) {
            // A concurrent request registered the same email after the check above.
            throw new ConflictException(EMAIL_ALREADY_REGISTERED, "Email is already registered");
        }
        customerRepository.updateNameByEmail(normalizedEmail, firstName, lastName);
        CustomerEntity customer = customerRepository.findByEmail(normalizedEmail);
        if (customer == null) {
            throw new IllegalStateException("Staff login " + normalizedEmail + " is missing after its insert");
        }
        return customer;
    }


    public CustomerEntity getCustomerByEmail(String email) {
        CustomerEntity customer = customerRepository.findByEmail(email.toLowerCase());
        if (customer == null) {
            throw new ResourceNotFoundException("Customer not found");
        }
        return customer;
    }


    /**
     * Followed by the lower-cased email: the session attribute in which {@link #getCustomerIdByEmail} keeps the id.
     * Declared here, next to its only user.
     */
    public static final String CUSTOMER_ID_ATTRIBUTE_PREFIX = CustomerService.class.getName() + ".CUSTOMER_ID:";

    /**
     * Followed by the lower-cased email: the session attribute with the time, in epoch milliseconds, of the database
     * read that the id next to it comes from.
     */
    public static final String CUSTOMER_ID_READ_AT_ATTRIBUTE_PREFIX =
            CustomerService.class.getName() + ".CUSTOMER_ID_READ_AT:";

    /**
     * How long a session answers with the id it remembers before it asks the database again.
     */
    private static final long CUSTOMER_ID_MAX_AGE_MILLIS = Duration.ofMinutes(5).toMillis();


    /**
     * The id of the customer with this email. The current request's session remembers it for 5 minutes after a
     * request has read it, so a session takes one pooled connection for it every 5 minutes instead of one per request.
     * Without a session (none is created for this), outside an HTTP request, or when the session cannot be read or
     * written (invalidated meanwhile, the session store down), every call is {@link #getCustomerByEmail}.
     *
     * <p>The session keeps two attributes named after the email, the id and the time of the database read it comes
     * from: a second login sent with the same session cookie inherits the first login's attributes
     * (sessionFixation().migrateSession() in AppConfig) and must not inherit its id. Both values are {@code Long}s,
     * which every release can read: pods of two releases share the sessions. The time is the clock of the pod that
     * wrote it. An id is trusted while its time is less than 5 minutes from this pod's clock, in either direction, so
     * what the writer's clock runs ahead of the reader's adds to the 5 minutes. A time found further away is removed
     * before the database is asked, so it cannot come within the 5 minutes later and vouch for the id again.
     *
     * <p>The 5 minutes are there because a session with an open tab never expires, while its id can stop being its
     * login's. Nothing in the application changes a login's email or deletes a customer, but a database can be
     * restored or recreated under live sessions (the h2 profile's database is new at every start, while the sessions
     * stay in Redis), and an id can belong to another login then. Such a session keeps its old answer for at most
     * 5 minutes after its last read and then gets the database's, a 404 included. Whoever restores or recreates a
     * database, or changes an email or deletes a customer in it, must still clear the sessions (or keep the
     * application stopped for 5 minutes) when that window matters.
     *
     * @throws ResourceNotFoundException when no customer has this email; the session then holds no time for the
     *                                   email, so no later request trusts an id it may still hold
     */
    public Long getCustomerIdByEmail(String email) {
        String idAttribute = CUSTOMER_ID_ATTRIBUTE_PREFIX + email.toLowerCase();
        String readAtAttribute = CUSTOMER_ID_READ_AT_ATTRIBUTE_PREFIX + email.toLowerCase();
        HttpSession session = existingSession();
        // Before the database read, so the id is never older than the time stored with it says.
        long now = System.currentTimeMillis();
        try {
            if (session != null) {
                // Two comparisons, not the distance: a stored time near Long.MIN_VALUE would overflow the difference.
                if (session.getAttribute(idAttribute) instanceof Long remembered
                        && session.getAttribute(readAtAttribute) instanceof Long readAt
                        && readAt > now - CUSTOMER_ID_MAX_AGE_MILLIS
                        && readAt < now + CUSTOMER_ID_MAX_AGE_MILLIS) {
                    // shortcut: not checked against the database for 5 minutes, so a restored or recreated database is
                    // answered from the session that long; a path that changes an email or deletes a customer must
                    // drop it.
                    return remembered;
                }
                // Not trusted now, so never again: a time from a clock running ahead would come within 5 minutes
                // later and vouch for an id the database may refuse below.
                session.removeAttribute(readAtAttribute);
            }
        } catch (RuntimeException unreadable) {
            // Invalidated meanwhile (a logout), or the session store failed: the database answers, and nothing is kept.
            session = null;
        }
        Long customerId = getCustomerByEmail(email).id();
        try {
            if (session != null) {
                // The time last: an id whose time was not written is read again, and no new time vouches for an old id.
                session.setAttribute(idAttribute, customerId);
                session.setAttribute(readAtAttribute, now);
            }
        } catch (RuntimeException unwritable) {
            // The request has its answer; the session's next request looks the id up again.
        }
        return customerId;
    }


    /**
     * The session of the request this thread serves, or null: outside a request, without a session, and when the
     * session store fails the lookup.
     */
    private static HttpSession existingSession() {
        try {
            return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes request
                    ? request.getRequest().getSession(false)
                    : null;
        } catch (RuntimeException sessionStoreFailure) {
            return null;
        }
    }


    @Transactional
    public void recordFailedLoginAttempt(String email) {
        if (email == null || email.isBlank()) {
            return;
        }
        String normalizedEmail = email.trim().toLowerCase();
        // No login holds a NUL (PostgreSQL refuses one, 22021); checked after the trim, so a trailing one still counts.
        if (normalizedEmail.indexOf('\0') >= 0) {
            return;
        }
        customerRepository.recordFailedLoginAttempt(
                normalizedEmail,
                LocalDateTime.now().plusMinutes(LOGIN_LOCK_MINUTES),
                LOGIN_LOCK_THRESHOLD
        );
    }


    @Transactional
    public void recordSuccessfulLogin(String email) {
        if (email == null || email.isBlank()) {
            return;
        }
        customerRepository.recordSuccessfulLogin(email.trim().toLowerCase(), LocalDateTime.now());
    }


    /**
     * Counts the UTF-8 bytes BCrypt reads, not characters: a common CJK character is three of them.
     *
     * @throws BadRequestException when the password is longer than BCrypt takes
     */
    private String encodePassword(String password) {
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new BadRequestException("Password must be at most " + MAX_PASSWORD_BYTES + " bytes");
        }
        return passwordEncoder.encode(password);
    }
}
