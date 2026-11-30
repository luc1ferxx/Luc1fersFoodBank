package io.github.luc1ferxx.foodbank;


import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.support.SQLErrorCodeSQLExceptionTranslator;
import org.springframework.jdbc.support.SQLErrorCodes;
import org.springframework.jdbc.support.SQLExceptionTranslator;


@Configuration(proxyBeanMethods = false)
public class JdbcConfig {

    /**
     * The exception translation of the application's JdbcTemplate: Spring Boot sets this bean on it, and the
     * NamedParameterJdbcTemplate and Spring Data JDBC run their statements through that JdbcTemplate. Spring's default
     * translation (SQLExceptionSubclassTranslator, then the SQL state class) leaves PostgreSQL's lock_not_available
     * (55P03: the pool's lock_timeout ran out, or a NOWAIT lock was refused) an UncategorizedSQLException, which the
     * Kafka listeners do not retry as transient and ApiExceptionHandler does not answer with 503. This maps 55P03 to
     * CannotAcquireLockException and hands every other SQLException to that default, its fallback. H2's lock timeout
     * (50200, SQL state HYT00) needs no code here: it is an SQLTimeoutException, which that default already makes a
     * QueryTimeoutException.
     */
    @Bean
    SQLExceptionTranslator sqlExceptionTranslator() {
        SQLErrorCodes lockNotAvailable = new SQLErrorCodes();
        lockNotAvailable.setUseSqlStateForTranslation(true);
        lockNotAvailable.setCannotAcquireLockCodes("55P03");
        return new SQLErrorCodeSQLExceptionTranslator(lockNotAvailable);
    }
}
