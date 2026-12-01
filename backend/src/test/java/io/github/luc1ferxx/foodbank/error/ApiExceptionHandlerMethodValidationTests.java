package io.github.luc1ferxx.foodbank.error;


import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.HandlerMethodValidationException;


import java.util.Set;
import java.util.stream.Stream;


/**
 * ApiExceptionHandler's answer to a request that fails Bean Validation, without a Spring context. No controller
 * parameter carries a constraint today, so a probe stands in for the first: Spring MVC then validates the method
 * itself, for the constrained parameter and for a {@code @Valid} body next to it alike. Each failure, and a
 * {@code @Validated} bean's ConstraintViolationException, gets the house 400 body that a {@code @Valid} body alone gets.
 */
class ApiExceptionHandlerMethodValidationTests {

    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new ValidationProbe())
            .setControllerAdvice(new ApiExceptionHandler(new ApiErrorResponseFactory()))
            .build();


    static Stream<Arguments> invalidRequests() {
        return Stream.of(
                Arguments.of(
                        Named.of("a constrained parameter", MockMvcRequestBuilders.get("/probe/limit?limit=0")),
                        HandlerMethodValidationException.class
                ),
                Arguments.of(
                        Named.of("a @Valid body next to a constrained parameter", MockMvcRequestBuilders
                                .post("/probe/limit-and-body")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"name\": \" \"}")),
                        HandlerMethodValidationException.class
                ),
                Arguments.of(
                        Named.of("a @Valid body alone", MockMvcRequestBuilders
                                .post("/probe/body")
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"name\": \" \"}")),
                        MethodArgumentNotValidException.class
                ),
                Arguments.of(
                        Named.of("a @Validated bean's violation", MockMvcRequestBuilders.get("/probe/violation")),
                        ConstraintViolationException.class
                )
        );
    }


    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidRequests")
    void aRequestFailingValidation_shouldAnswerTheHouse400Body(
            RequestBuilder request,
            Class<? extends Exception> raised
    ) throws Exception {
        mockMvc.perform(request)
                .andExpect(MockMvcResultMatchers.status().isBadRequest())
                .andExpect(MockMvcResultMatchers.jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.message").value("Request validation failed"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.status").value(400))
                .andExpect(result -> Assertions.assertInstanceOf(raised, result.getResolvedException()));
    }


    @RestController
    static class ValidationProbe {

        @GetMapping("/probe/limit")
        int limit(@RequestParam @Min(1) int limit) {
            return limit;
        }


        @PostMapping("/probe/limit-and-body")
        String limitAndBody(@RequestParam(defaultValue = "1") @Min(1) int limit, @Valid @RequestBody NameBody body) {
            return body.name();
        }


        @PostMapping("/probe/body")
        String body(@Valid @RequestBody NameBody body) {
            return body.name();
        }


        @GetMapping("/probe/violation")
        void violation() {
            throw new ConstraintViolationException("limit: must be greater than or equal to 1", Set.of());
        }
    }


    record NameBody(@NotBlank String name) {
    }
}
