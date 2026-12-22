package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.datasource.ReadYourWritesTracker;
import io.github.luc1ferxx.foodbank.error.ApiErrorResponseWriter;
import io.github.luc1ferxx.foodbank.error.ApiExceptionHandler;
import io.github.luc1ferxx.foodbank.exception.PasswordHashingBusyException;
import io.github.luc1ferxx.foodbank.security.FetchMetadataFilter;
import io.github.luc1ferxx.foodbank.security.ManagementServerRequestMatcher;
import io.github.luc1ferxx.foodbank.security.OffCarrierPasswordEncoder;
import io.github.luc1ferxx.foodbank.security.RateLimitingFilter;
import io.github.luc1ferxx.foodbank.service.CustomerService;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.security.autoconfigure.web.servlet.PathRequest;
import org.springframework.boot.security.autoconfigure.actuate.web.servlet.EndpointRequest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.AuthenticationServiceException;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.annotation.web.configurers.HeadersConfigurer;
import org.springframework.security.config.annotation.web.configurers.RequestCacheConfigurer;
import org.springframework.security.config.observation.SecurityObservationSettings;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.provisioning.JdbcUserDetailsManager;
import org.springframework.security.provisioning.UserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.logout.HttpStatusReturningLogoutSuccessHandler;
import org.springframework.security.web.authentication.logout.LogoutFilter;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter;
import org.springframework.security.web.header.writers.StaticHeadersWriter;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.session.config.SessionRepositoryCustomizer;
import org.springframework.session.data.redis.RedisSessionMapper;
import org.springframework.session.data.redis.RedisSessionRepository;


import java.io.IOException;


@Configuration
public class AppConfig {

    private static final Logger LOGGER = LoggerFactory.getLogger(AppConfig.class);

    // Both lookups of a login; V16's indexes on LOWER(email) serve them (LoginEmailIndexPostgresTests).
    static final String USERS_BY_EMAIL_QUERY = """
            SELECT email,
                   password,
                   (enabled
                       AND account_status = 'ACTIVE'
                       AND (locked_until IS NULL OR locked_until <= CURRENT_TIMESTAMP)) AS enabled
            FROM customers
            WHERE LOWER(email) = LOWER(?)
            """;

    static final String AUTHORITIES_BY_EMAIL_QUERY = "SELECT email, authority FROM authorities WHERE LOWER(email) = LOWER(?)";


    /**
     * Runs on Boot's JdbcTemplate, which carries JdbcConfig's translation, instead of building its own: a PostgreSQL
     * lock timeout in the inserts of a signup or a staff login is then a CannotAcquireLockException (503), not an
     * UncategorizedSQLException (500). A name holding U+0000 is an unknown account without a query, so the form login
     * answers it like any other unknown email (401) instead of meeting PostgreSQL's refusal of the NUL.
     */
    @Bean
    UserDetailsManager users(JdbcTemplate jdbcTemplate) {
        JdbcUserDetailsManager userDetailsManager = new JdbcUserDetailsManager() {
            @Override
            public UserDetails loadUserByUsername(String username) {
                // No login holds a NUL: PostgreSQL refuses one in text (SQL state 22021). Only an inner one gets
                // here, since the form login trims the name.
                if (username != null && username.indexOf('\0') >= 0) {
                    throw new UsernameNotFoundException("No login holds a NUL character");
                }
                return super.loadUserByUsername(username);
            }
        };
        userDetailsManager.setJdbcTemplate(jdbcTemplate);
        userDetailsManager.setCreateUserSql("INSERT INTO customers (email, password, enabled) VALUES (?,?,?)");
        userDetailsManager.setCreateAuthoritySql("INSERT INTO authorities (email, authority) values (?,?)");
        userDetailsManager.setUsersByUsernameQuery(USERS_BY_EMAIL_QUERY);
        userDetailsManager.setAuthoritiesByUsernameQuery(AUTHORITIES_BY_EMAIL_QUERY);
        return userDetailsManager;
    }


    /**
     * Spring Security observes every request's filter chain (before and after the servlet), the secured request and
     * its authorization: four observations and four spans of a traced request that nothing reads. Off here, it never
     * installs them. Not with management.observations.enable: Spring Security still opens the scope of an
     * authorization observation turned off there, without a span, and the session read inside it would leave the
     * request's trace (OutboxKafkaTraceContinuityTests). The authentication observation of logins stays (filterChain).
     */
    @Bean
    SecurityObservationSettings securityObservationSettings() {
        return SecurityObservationSettings.withDefaults()
                .shouldObserveRequests(false) // withDefaults()'s value too; kept should that default change
                .shouldObserveAuthorizations(false)
                .build();
    }


    /**
     * A session is saved in two steps: does its key exist, then write the changed fields. A logout or an expiry in
     * between leaves a hash without creationTime. Spring Session's mapper throws on one, so every request that looked
     * the session up, a login too, was a 500 until the hash expired. Here it is no session, and findById deletes it.
     */
    @Bean
    SessionRepositoryCustomizer<RedisSessionRepository> sessionRepositoryCustomizer() {
        RedisSessionMapper mapper = new RedisSessionMapper();
        return repository -> repository.setRedisSessionMapper((sessionId, hash) -> {
            try {
                return mapper.apply(sessionId, hash);
            } catch (IllegalStateException ex) {
                return null;
            }
        });
    }


    /**
     * Hashes and checks on the encoder's own platform threads, never on a request's virtual thread, whose carrier a
     * BCrypt check would keep until it ended (OffCarrierPasswordEncoder). Spring closes the bean, and with it those
     * threads, with the context. The pool's meters are registered here, on the encoder itself.
     */
    @Bean
    OffCarrierPasswordEncoder passwordEncoder(@Value("${app.security.password-hash-threads:0}") int threadLimit,
                                              MeterRegistry meters) {
        OffCarrierPasswordEncoder encoder =
                new OffCarrierPasswordEncoder(PasswordEncoderFactories.createDelegatingPasswordEncoder(), threadLimit);
        encoder.registerMeters(meters);
        return encoder;
    }


    @Bean
    public SecurityFilterChain filterChain(
            HttpSecurity http,
            AuthenticationConfiguration authenticationConfiguration,
            ObjectProvider<ObjectPostProcessor<AuthenticationManager>> authenticationManagerPostProcessor,
            ObjectProvider<ReadYourWritesTracker> readYourWrites,
            RateLimitingFilter rateLimitingFilter,
            CustomerService customerService,
            ApiErrorResponseWriter apiErrorResponseWriter
    ) throws Exception {
        // The password check (a ProviderManager) goes through the post-processor that adds Spring Security's
        // authentication observation, as the manager HttpSecurity builds by default does: the observation covers the
        // same work and keeps its authentication_method tag.
        AuthenticationManager passwordCheck = authenticationManagerPostProcessor
                .getIfUnique(ObjectPostProcessor::identity)
                .postProcess(authenticationConfiguration.getAuthenticationManager());
        // A login records itself (last_login_at, its failed attempts reset) inside the authentication, before Spring
        // Security saves the signed-in session. When the database is too busy for that update, the login fails as a
        // whole: the failure handler answers 503 and no session exists, as for a wrong password it cannot count, so
        // the answer never tells a right password from a wrong one.
        // A password check that found no password-hash thread fails the login the same way, before it judged the
        // password. Spring Security lets that exception through as it is, for a known and an unknown email alike (the
        // provider runs a dummy check for the unknown one), and the login filter catches only an
        // AuthenticationException.
        AuthenticationManager recordingLogin = authentication -> {
            Authentication result;
            try {
                result = passwordCheck.authenticate(authentication);
            } catch (PasswordHashingBusyException ex) {
                throw new AuthenticationServiceException("The password could not be checked", ex);
            }
            try {
                customerService.recordSuccessfulLogin(result.getName());
            } catch (RuntimeException ex) {
                if (!databaseBusy(ex)) {
                    throw ex;
                }
                throw new AuthenticationServiceException("The login could not be recorded", ex);
            }
            return result;
        };
        http
                .authenticationManager(recordingLogin)
                // No CSRF token (CodeQL java/spring-disabled-csrf-protection, accepted): the API is JSON over fetch
                // from the same origin, and a token would need every fetch in the frontend to read and send it. The
                // session cookie is SameSite=Lax (application.yml), so a browser sends it on no cross-site POST, PUT,
                // PATCH or DELETE. It does send it on a top-level cross-site GET, so logout answers POST only (below).
                // Lax covers neither a page on another host of the same site (staging.onlineorder.example.com next to
                // onlineorder.example.com), whose requests all carry the cookie, nor login CSRF (a cross-site form
                // signing the victim in to the attacker's account), since a login needs no cookie. Fetch Metadata
                // covers both for a browser that sends Sec-Fetch-Site: FetchMetadataFilter refuses a write it marks
                // same-site or cross-site. Browsers send it only over HTTPS or to localhost, and older ones not at
                // all: a request without it still relies on SameSite alone.
                .csrf(AbstractHttpConfigurer::disable)
                // Before the logout, the login and the rate limiter, which all run before authorizeHttpRequests: a
                // refused request ends no session, signs no one in and takes no token.
                .addFilterBefore(new FetchMetadataFilter(apiErrorResponseWriter), LogoutFilter.class)
                .addFilterBefore(rateLimitingFilter, UsernamePasswordAuthenticationFilter.class)
                .headers(headers -> headers
                        .frameOptions(HeadersConfigurer.FrameOptionsConfig::sameOrigin)
                        .contentSecurityPolicy(csp -> csp.policyDirectives(
                                "default-src 'self'; " +
                                        "img-src 'self' data: https:; " +
                                        "style-src 'self' 'unsafe-inline'; " +
                                        "script-src 'self'; " +
                                        "connect-src 'self'; " +
                                        "frame-ancestors 'self'"
                        ))
                        .referrerPolicy(referrer -> referrer.policy(
                                ReferrerPolicyHeaderWriter.ReferrerPolicy.STRICT_ORIGIN_WHEN_CROSS_ORIGIN
                        ))
                        .addHeaderWriter(new StaticHeadersWriter("Permissions-Policy", "geolocation=(), microphone=(), camera=()"))
                )
                .authorizeHttpRequests(auth ->
                        auth
                                // Spring Boot's error page for an error the request already got (a 415, 406, 500), not a 401.
                                .dispatcherTypeMatchers(DispatcherType.ERROR).permitAll()
                                .requestMatchers(PathRequest.toStaticResources().atCommonLocations()).permitAll()
                                .requestMatchers(EndpointRequest.to("health", "info")).permitAll()
                                // Separate management port (in-cluster only): Prometheus scrapes and probes.
                                .requestMatchers(new ManagementServerRequestMatcher()).permitAll()
                                .requestMatchers(EndpointRequest.toAnyEndpoint()).hasRole("ADMIN")
                                .requestMatchers("/h2-console/**").permitAll()
                                .requestMatchers(HttpMethod.GET, "/v3/api-docs/**", "/swagger-ui.html", "/swagger-ui/**").permitAll()
                                .requestMatchers(HttpMethod.GET, "/", "/index.html", "/*.json", "/*.png", "/static/**").permitAll()
                                .requestMatchers(HttpMethod.POST, "/login", "/logout", "/signup").permitAll()
                                .requestMatchers(HttpMethod.GET, "/restaurants", "/restaurants/**", "/restaurant/**").permitAll()
                                .requestMatchers(HttpMethod.GET, "/admin/outbox/events/failed").hasRole("ADMIN")
                                .requestMatchers(HttpMethod.POST, "/admin/outbox/events/*/retry", "/admin/outbox/events/*/abandon").hasRole("ADMIN")
                                .requestMatchers(HttpMethod.PATCH, "/admin/menu-items/*", "/admin/restaurants/*").hasRole("ADMIN")
                                .requestMatchers("/admin/menu-items/*/stock").hasRole("ADMIN")
                                .requestMatchers(HttpMethod.PATCH, "/orders/*/status").hasRole("ADMIN")
                                // An unpaid PLACED order takes stock that only its cancel gives back: an admin tool
                                // (a phone order), or any login could hold an item's remainder without paying.
                                .requestMatchers(HttpMethod.POST, "/cart/checkout").hasRole("ADMIN")
                                .requestMatchers(HttpMethod.POST, "/dead-letters/*/replay").hasRole("ADMIN")
                                .requestMatchers("/admin/audit-log").hasRole("ADMIN")
                                // Fulfilment: merchant endpoints are scoped to the merchant's restaurant in the service.
                                .requestMatchers("/merchant/**").hasRole("MERCHANT")
                                .requestMatchers("/admin/deliveries/**", "/admin/deliveries").hasRole("ADMIN")
                                // Staff: provisioning is admin-only; riders reach only their own data (checked in the
                                // service, which also answers 403 for a deactivated merchant or rider).
                                .requestMatchers("/admin/merchants/**", "/admin/merchants").hasRole("ADMIN")
                                .requestMatchers("/admin/riders/**", "/admin/riders").hasRole("ADMIN")
                                // After-sales: arbitration and refund operations are admin-only (ADR 0002 11.4).
                                .requestMatchers("/admin/after-sales/**", "/admin/after-sales").hasRole("ADMIN")
                                .requestMatchers("/admin/refunds/**", "/admin/refunds").hasRole("ADMIN")
                                .requestMatchers("/rider/**").hasRole("RIDER")
                                // A new /admin route without a rule of its own above is still admin-only.
                                .requestMatchers("/admin/**").hasRole("ADMIN")
                                .anyRequest().authenticated()
                )
                .exceptionHandling(exception -> exception
                        .authenticationEntryPoint((request, response, ex) ->
                                apiErrorResponseWriter.write(
                                        request,
                                        response,
                                        HttpStatus.UNAUTHORIZED,
                                        "UNAUTHORIZED",
                                        "Authentication required"
                                ))
                        .accessDeniedHandler((request, response, ex) ->
                                apiErrorResponseWriter.write(
                                        request,
                                        response,
                                        HttpStatus.FORBIDDEN,
                                        "FORBIDDEN",
                                        "Access denied"
                                ))
                )
                // JSON API: nothing redirects to a saved request after login, so do not create a session per anonymous 401.
                .requestCache(RequestCacheConfigurer::disable)
                .sessionManagement(session -> session
                        // Not changeSessionId(): RedisSessionRepository renames the key at commit with a plain RENAME,
                        // which fails the second of two logins sent with one cookie. The price on JDK 21 is two pinned
                        // Redis calls under the session mutex (docs/operations.md, "Request threads: virtual threads").
                        .sessionFixation(sessionFixation -> sessionFixation.migrateSession())
                )
                .formLogin(form -> form
                        .successHandler((req, res, auth) -> {
                            // recordingLogin's update committed before the session existed: its read-your-writes
                            // window goes into the session now (the tracker exists only with read replicas).
                            readYourWrites.ifAvailable(ReadYourWritesTracker::recordWrite);
                            res.setStatus(HttpStatus.OK.value());
                        })
                        .failureHandler((req, res, ex) -> {
                            // The password check found no password-hash thread, or the account lookup or the login's
                            // own update (recordingLogin) found the database busy: the attempt has no outcome to count.
                            if (passwordHashingBusy(ex.getCause())) {
                                writeBusy(apiErrorResponseWriter, req, res, "Password hashing busy", ex.getCause());
                                return;
                            }
                            if (databaseBusy(ex.getCause())) {
                                writeBusy(apiErrorResponseWriter, req, res, "Database busy", ex.getCause());
                                return;
                            }
                            // Every other failed login makes this update, a locked or disabled account's too (it keeps a
                            // lock as it is), so a busy database answers them the same 503 as any other account.
                            try {
                                customerService.recordFailedLoginAttempt(req.getParameter("username"));
                            } catch (RuntimeException updateFailed) {
                                if (!databaseBusy(updateFailed)) {
                                    throw updateFailed;
                                }
                                writeBusy(apiErrorResponseWriter, req, res, "Database busy", updateFailed);
                                return;
                            }
                            apiErrorResponseWriter.write(
                                    req,
                                    res,
                                    HttpStatus.UNAUTHORIZED,
                                    "UNAUTHORIZED",
                                    "Invalid email or password"
                            );
                        })
                )
                .logout(logout -> logout
                        // POST only: with CSRF off, Spring Security also logs out on GET, PUT and DELETE /logout.
                        .logoutRequestMatcher(PathPatternRequestMatcher.pathPattern(HttpMethod.POST, "/logout"))
                        .deleteCookies("SESSION", "JSESSIONID")
                        .logoutSuccessHandler(new HttpStatusReturningLogoutSuccessHandler(HttpStatus.OK))
                );
        return http.build();
    }


    /**
     * The database was too busy for the login, anywhere in the cause chain: one of the types ApiExceptionHandler
     * answers with 503 (no connection from the pool, lock_timeout, a deadlock, statement_timeout). A failed account
     * lookup arrives wrapped in Spring Security's InternalAuthenticationServiceException, a pool timeout in
     * CannotGetJdbcConnectionException or CannotCreateTransactionException, or with read replicas in
     * TransientDataAccessResourceException over Hikari's SQLTransientConnectionException.
     */
    private static boolean databaseBusy(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            for (Class<? extends Exception> busy : ApiExceptionHandler.DATABASE_BUSY) {
                if (busy.isInstance(cause)) {
                    return true;
                }
            }
        }
        return false;
    }


    /**
     * The password check found every password-hash thread busy and their queue full, anywhere in the cause chain:
     * recordingLogin wraps the exception as it leaves Spring Security, and a provider that met it inside the account
     * lookup would wrap it in InternalAuthenticationServiceException.
     */
    private static boolean passwordHashingBusy(Throwable ex) {
        for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
            if (cause instanceof PasswordHashingBusyException) {
                return true;
            }
        }
        return false;
    }


    /**
     * The login's password check found no password-hash thread, or its account lookup or update got no connection
     * from the pool, hit lock_timeout, a deadlock or statement_timeout: the 503, Retry-After and WARN line that
     * ApiExceptionHandler gives all of these but the pool (its 503 for the pool has neither), since it does not reach
     * the form login's handlers in the security filter chain.
     *
     * @param what the start of the WARN line: "Password hashing busy" or "Database busy"
     */
    private static void writeBusy(
            ApiErrorResponseWriter apiErrorResponseWriter,
            HttpServletRequest request,
            HttpServletResponse response,
            String what,
            Throwable ex
    ) throws IOException {
        LOGGER.warn("{}, answered 503: POST /login: {}", what, ex.toString());
        // Before the body: a header set once the writer has committed the response is dropped.
        response.setHeader(HttpHeaders.RETRY_AFTER, "1");
        apiErrorResponseWriter.write(
                request,
                response,
                HttpStatus.SERVICE_UNAVAILABLE,
                "SERVICE_UNAVAILABLE",
                "Service temporarily unavailable, please retry"
        );
    }
}
