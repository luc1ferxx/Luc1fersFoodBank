package io.github.luc1ferxx.foodbank.error;


import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;


/**
 * ApiExceptionHandler's answer to a required request parameter that is missing, without a Spring context. No mapping
 * has a required one today, so a probe stands in for the first: the parameter absent, or empty (for a Long that is
 * missing after conversion), gets the house 400 body, which names only the parameter.
 */
class ApiExceptionHandlerMissingParameterTests {

    private final MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new RequiredParameterProbe())
            .setControllerAdvice(new ApiExceptionHandler(new ApiErrorResponseFactory()))
            .build();


    @ParameterizedTest
    @ValueSource(strings = {"/probe/required-parameter", "/probe/required-parameter?id="})
    void aMissingRequiredParameter_shouldAnswer400NamingOnlyTheParameter(String uri) throws Exception {
        mockMvc.perform(MockMvcRequestBuilders.get(uri))
                .andExpect(MockMvcResultMatchers.status().isBadRequest())
                .andExpect(MockMvcResultMatchers.jsonPath("$.code").value("BAD_REQUEST"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.message").value("Missing request parameter 'id'"))
                .andExpect(MockMvcResultMatchers.jsonPath("$.status").value(400));
    }


    @RestController
    static class RequiredParameterProbe {

        @GetMapping("/probe/required-parameter")
        Long probe(@RequestParam Long id) {
            return id;
        }
    }
}
