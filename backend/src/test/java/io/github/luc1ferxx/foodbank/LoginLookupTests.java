package io.github.luc1ferxx.foodbank;


import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.provisioning.UserDetailsManager;


/**
 * The login's account lookup (AppConfig's users bean) on a JdbcTemplate that only records its calls.
 */
class LoginLookupTests {

    /**
     * PostgreSQL refuses U+0000 in text (SQL state 22021), so no login holds one. A name with a NUL is an unknown
     * account before any query. On PostgreSQL the query used to fail, which Spring Security reports as an internal
     * authentication error, logged at ERROR, rather than as an unknown email.
     */
    @Test
    void aNameHoldingANul_shouldBeAnUnknownAccountWithoutAQuery() {
        JdbcTemplate jdbcTemplate = Mockito.mock(JdbcTemplate.class);
        UserDetailsManager users = new AppConfig().users(jdbcTemplate);

        Assertions.assertThrows(UsernameNotFoundException.class, () -> users.loadUserByUsername("ann\u0000x@example.com"));

        Mockito.verifyNoInteractions(jdbcTemplate);
    }
}
