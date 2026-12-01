package io.github.luc1ferxx.foodbank.error;


import jakarta.servlet.ServletException;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;


import java.sql.SQLException;


/**
 * ApiExceptionHandler's answer to a write the database refused, without a Spring context or a database. PostgreSQL
 * refuses U+0000 in text with SQL state 22021, which Spring translates to DataIntegrityViolationException: that one,
 * with the state anywhere in its cause chain, is 400 BAD_REQUEST, and any other integrity violation leaves the handler
 * as it came, so the request fails as it did before (a 500 on Tomcat). StaffAccountsPostgresIntegrationTests sends a
 * real NUL to PostgreSQL.
 */
class ApiExceptionHandlerNulCharacterTests {

    private static final String POSTGRES_NUL_MESSAGE = "ERROR: invalid byte sequence for encoding \"UTF8\": 0x00";

    private final FailingWriteProbe probe = new FailingWriteProbe();
    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(probe)
            .setControllerAdvice(new ApiExceptionHandler(new ApiErrorResponseFactory()))
            .build();


    @ParameterizedTest
    @ValueSource(strings = {"/probe/nul", "/probe/nul-deeper"})
    void aNulRefusedByPostgres_shouldAnswer400(String uri) throws Exception {
        mockMvc.perform(MockMvcRequestBuilders.post(uri))
                .andExpect(MockMvcResultMatchers.status().isBadRequest())
                .andExpect(MockMvcResultMatchers.jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.message").value("Text must not contain the NUL character"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.status").value(400));
    }


    @Test
    void anotherIntegrityViolation_shouldLeaveTheHandlerUnmapped() {
        ServletException thrown = Assertions.assertThrows(
                ServletException.class,
                () -> mockMvc.perform(MockMvcRequestBuilders.post("/probe/duplicate"))
        );

        Assertions.assertSame(probe.duplicate, thrown.getCause());
    }


    @RestController
    static class FailingWriteProbe {

        final DataIntegrityViolationException duplicate = new DataIntegrityViolationException(
                "INSERT failed",
                new SQLException("ERROR: duplicate key value violates unique constraint", "23505")
        );


        @PostMapping("/probe/nul")
        void nul() {
            throw new DataIntegrityViolationException("INSERT failed", new SQLException(POSTGRES_NUL_MESSAGE, "22021"));
        }


        @PostMapping("/probe/nul-deeper")
        void nulDeeper() {
            throw new DataIntegrityViolationException(
                    "INSERT failed",
                    new IllegalStateException("wrapped", new SQLException(POSTGRES_NUL_MESSAGE, "22021"))
            );
        }


        @PostMapping("/probe/duplicate")
        void duplicate() {
            throw duplicate;
        }
    }
}
