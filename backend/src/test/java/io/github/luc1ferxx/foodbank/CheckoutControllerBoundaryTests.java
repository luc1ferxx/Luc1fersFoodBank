package io.github.luc1ferxx.foodbank;

import io.github.luc1ferxx.foodbank.controller.CartController;
import io.github.luc1ferxx.foodbank.controller.PaymentController;
import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.model.PaymentCheckoutBody;
import io.github.luc1ferxx.foodbank.service.CartExpectation;
import io.github.luc1ferxx.foodbank.service.CartService;
import io.github.luc1ferxx.foodbank.service.CustomerService;
import io.github.luc1ferxx.foodbank.service.PaymentService;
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

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class CheckoutControllerBoundaryTests {

    private static final Long CUSTOMER_ID = 1L;

    @Mock
    private CartService cartService;

    @Mock
    private CustomerService customerService;

    @Mock
    private PaymentService paymentService;

    private MockMvc cartMockMvc;
    private MockMvc paymentMockMvc;


    @BeforeEach
    void setup() {
        cartMockMvc = MockMvcBuilders.standaloneSetup(new CartController(cartService, customerService)).build();
        paymentMockMvc = MockMvcBuilders.standaloneSetup(new PaymentController(customerService, paymentService)).build();
    }


    @Test
    void cartCheckout_whenIdempotencyHeaderIsMissing_shouldDelegateToServiceValidation() throws Exception {
        Mockito.when(customerService.getCustomerIdByEmail("buyer@example.com")).thenReturn(CUSTOMER_ID);
        Mockito.when(cartService.placeOrder(CUSTOMER_ID, null, CartExpectation.LEGACY))
                .thenThrow(new BadRequestException("Idempotency-Key header is required"));

        cartMockMvc.perform(post("/cart/checkout").principal(principal()))
                .andExpect(status().isBadRequest());

        Mockito.verify(cartService).placeOrder(CUSTOMER_ID, null, CartExpectation.LEGACY);
    }


    @Test
    void paymentCheckout_whenBodyIsMissing_shouldDelegateToServiceValidation() throws Exception {
        Mockito.when(customerService.getCustomerIdByEmail("buyer@example.com")).thenReturn(CUSTOMER_ID);
        Mockito.when(paymentService.payAndCheckout(CUSTOMER_ID, "key-1", null))
                .thenThrow(new BadRequestException("Payment details are required"));

        paymentMockMvc.perform(post("/payments/checkout")
                        .principal(principal())
                        .header("Idempotency-Key", "key-1"))
                .andExpect(status().isBadRequest());

        Mockito.verify(paymentService).payAndCheckout(CUSTOMER_ID, "key-1", null);
    }


    @Test
    void paymentCheckout_whenIdempotencyHeaderIsMissing_shouldDelegateToServiceValidation() throws Exception {
        Mockito.when(customerService.getCustomerIdByEmail("buyer@example.com")).thenReturn(CUSTOMER_ID);
        Mockito.when(paymentService.payAndCheckout(Mockito.eq(CUSTOMER_ID), Mockito.isNull(), Mockito.any(PaymentCheckoutBody.class)))
                .thenThrow(new BadRequestException("Idempotency-Key header is required"));

        paymentMockMvc.perform(post("/payments/checkout")
                        .principal(principal())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "cardholderName": "Buyer",
                                  "cardNumber": "4242424242424242",
                                  "expiry": "12/30",
                                  "cvv": "123"
                                }
                                """))
                .andExpect(status().isBadRequest());

        Mockito.verify(paymentService).payAndCheckout(Mockito.eq(CUSTOMER_ID), Mockito.isNull(), Mockito.any(PaymentCheckoutBody.class));
    }


    @Test
    void paymentCheckout_whenPaymentFieldsAreInvalid_shouldDelegateToServiceValidation() throws Exception {
        Mockito.when(customerService.getCustomerIdByEmail("buyer@example.com")).thenReturn(CUSTOMER_ID);
        Mockito.when(paymentService.payAndCheckout(Mockito.eq(CUSTOMER_ID), Mockito.eq("key-1"), Mockito.any(PaymentCheckoutBody.class)))
                .thenThrow(new BadRequestException("Cardholder name is required"));

        paymentMockMvc.perform(post("/payments/checkout")
                        .principal(principal())
                        .header("Idempotency-Key", "key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "cardholderName": "",
                                  "cardNumber": "4242424242424242",
                                  "expiry": "12/30",
                                  "cvv": "123"
                                }
                                """))
                .andExpect(status().isBadRequest());

        Mockito.verify(paymentService).payAndCheckout(Mockito.eq(CUSTOMER_ID), Mockito.eq("key-1"), Mockito.any(PaymentCheckoutBody.class));
    }


    private Principal principal() {
        return () -> "buyer@example.com";
    }
}
