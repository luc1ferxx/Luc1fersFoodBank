package io.github.luc1ferxx.foodbank;

import io.github.luc1ferxx.foodbank.controller.OrderController;
import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.service.CustomerService;
import io.github.luc1ferxx.foodbank.service.OrderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.security.Principal;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class OrderControllerIdempotencyTests {

    private static final Long ACTOR_ID = 7L;

    @Mock
    private CustomerService customerService;

    @Mock
    private OrderService orderService;

    private MockMvc mockMvc;

    @BeforeEach
    void setup() {
        mockMvc = MockMvcBuilders.standaloneSetup(new OrderController(customerService, orderService)).build();
    }

    @Test
    void updateOrderStatus_whenIdempotencyKeyHeaderIsMissing_shouldReturnBadRequestBeforeCreatingIdempotencyRecord() throws Exception {
        mockMvc.perform(patch("/orders/5/status")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isBadRequest());

        Mockito.verifyNoInteractions(customerService, orderService);
    }

    @Test
    void cancelOrder_whenIdempotencyKeyHeaderIsMissing_shouldReturnBadRequestBeforeCreatingIdempotencyRecord() throws Exception {
        mockMvc.perform(post("/orders/5/cancel")
                        .principal(principal()))
                .andExpect(status().isBadRequest());

        Mockito.verifyNoInteractions(customerService, orderService);
    }

    @Test
    void updateOrderStatus_whenIdempotencyKeyHeaderIsBlank_shouldReturnBadRequestFromServiceValidation() throws Exception {
        Mockito.when(customerService.getCustomerIdByEmail("admin@example.com")).thenReturn(ACTOR_ID);
        Mockito.when(orderService.idempotentTransitionOrderStatus(ACTOR_ID, 5L, "ACCEPTED", "   "))
                .thenThrow(new BadRequestException("Idempotency-Key header is required"));

        mockMvc.perform(patch("/orders/5/status")
                        .principal(principal())
                        .header("Idempotency-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void updateOrderStatus_whenIdempotencyKeyHeaderIsTooLong_shouldReturnBadRequestFromServiceValidation() throws Exception {
        String tooLongKey = "x".repeat(256);
        Mockito.when(customerService.getCustomerIdByEmail("admin@example.com")).thenReturn(ACTOR_ID);
        Mockito.when(orderService.idempotentTransitionOrderStatus(ACTOR_ID, 5L, "ACCEPTED", tooLongKey))
                .thenThrow(new BadRequestException("Idempotency-Key header must be 255 characters or fewer"));

        mockMvc.perform(patch("/orders/5/status")
                        .principal(principal())
                        .header("Idempotency-Key", tooLongKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"status\":\"ACCEPTED\"}"))
                .andExpect(status().isBadRequest());
    }

    private Principal principal() {
        return () -> "admin@example.com";
    }
}
