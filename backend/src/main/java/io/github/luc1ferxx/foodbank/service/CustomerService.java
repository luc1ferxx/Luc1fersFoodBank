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
     * The id of the customer with this email. The current request's session remembers it once a request has read it,
     * so the session's later requests take no pooled connection for it. Without a session (none is created for this),
     * outside an HTTP request, or when the session cannot be read or written (invalidated meanwhile, the session store
     * down), every call is {@link #getCustomerByEmail}.
     *
     * <p>The session attribute is named after the email: a second login sent with the same session cookie inherits the
     * first login's attributes (sessionFixation().migrateSession() in AppConfig) and must not inherit its id. The
     * value is a {@code Long}, which every release can read: pods of two releases share the sessions.
     *
     * <p>Nothing in the application changes a login's email or deletes a customer. Whoever does that in the database,
     * or restores or recreates a database so that an id belongs to another login (the h2 profile's database is new at
     * every start, while the sessions stay in Redis), must clear the sessions too.
     *
     * @throws ResourceNotFoundException when no customer has this email; nothing is remembered then
     */
    public Long getCustomerIdByEmail(String email) {
        String attribute = CUSTOMER_ID_ATTRIBUTE_PREFIX + email.toLowerCase();
        HttpSession session = existingSession();
        try {
            if (session != null && session.getAttribute(attribute) instanceof Long remembered) {
                // shortcut: never read from the database again, until a path changes an email or deletes a customer.
                return remembered;
            }
        } catch (RuntimeException unreadable) {
            // Invalidated meanwhile (a logout), or the session store failed: the database answers, and nothing is kept.
            session = null;
        }
        Long customerId = getCustomerByEmail(email).id();
        try {
            if (session != null) {
                session.setAttribute(attribute, customerId);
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
