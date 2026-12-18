package io.github.luc1ferxx.foodbank.controller;


import io.github.luc1ferxx.foodbank.model.AddToCartBody;
import io.github.luc1ferxx.foodbank.model.CartCheckoutBody;
import io.github.luc1ferxx.foodbank.model.CartDto;
import io.github.luc1ferxx.foodbank.model.OrderDto;
import io.github.luc1ferxx.foodbank.model.UpdateCartItemBody;
import io.github.luc1ferxx.foodbank.service.CartExpectation;
import io.github.luc1ferxx.foodbank.service.CartService;
import io.github.luc1ferxx.foodbank.service.CustomerService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;


import java.security.Principal;


@RestController
public class CartController {

    private final CartService cartService;
    private final CustomerService customerService;


    public CartController(
            CartService cartService,
            CustomerService customerService
    ) {
        this.cartService = cartService;
        this.customerService = customerService;
    }


    @GetMapping("/cart")
    public CartDto getCart(Principal principal, @RequestParam(defaultValue = "false") boolean latest) {
        Long customerId = customerService.getCustomerIdByEmail(principal.getName());
        return latest ? cartService.getLatestCart(customerId) : cartService.getCart(customerId);
    }


    @PostMapping("/cart")
    public CartDto addToCart(
            Principal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody AddToCartBody body
    ) {
        Long customerId = customerService.getCustomerIdByEmail(principal.getName());
        return cartService.addMenuItemToCart(customerId, body.menuId(), Boolean.TRUE.equals(body.replaceCart()),
                CartExpectation.edit(body.expectedCartId(), body.expectedCartVersion()), idempotencyKey);
    }


    /**
     * Empties the cart: 204, also when it was already empty.
     */
    @DeleteMapping("/cart")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void clearCart(
            Principal principal,
            @RequestParam(value = "expected_cart_id", required = false) String expectedId,
            @RequestParam(value = "expected_cart_version", required = false) String expectedVersion
    ) {
        Long customerId = customerService.getCustomerIdByEmail(principal.getName());
        cartService.clearCart(customerId, CartExpectation.deletion(expectedId, expectedVersion));
    }


    @PutMapping("/cart/items/{orderItemId:\\d+}")
    public CartDto updateCartItem(
            Principal principal,
            @PathVariable("orderItemId") Long orderItemId,
            @Valid @RequestBody UpdateCartItemBody body
    ) {
        Long customerId = customerService.getCustomerIdByEmail(principal.getName());
        return cartService.updateOrderItemQuantity(customerId, orderItemId, body.quantity(),
                CartExpectation.edit(body.expectedCartId(), body.expectedCartVersion()));
    }


    @DeleteMapping("/cart/items/{orderItemId:\\d+}")
    public CartDto removeCartItem(
            Principal principal,
            @PathVariable("orderItemId") Long orderItemId,
            @RequestParam(value = "expected_cart_id", required = false) String expectedId,
            @RequestParam(value = "expected_cart_version", required = false) String expectedVersion
    ) {
        Long customerId = customerService.getCustomerIdByEmail(principal.getName());
        return cartService.updateOrderItemQuantity(customerId, orderItemId, 0,
                CartExpectation.deletion(expectedId, expectedVersion));
    }


    /**
     * Checks out the caller's cart as an unpaid PLACED order, which takes stock like a paid one. Admins only
     * ({@code AppConfig}); customers check out through POST /payments/checkout.
     */
    @PostMapping("/cart/checkout")
    public OrderDto checkout(
            Principal principal,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @Valid @RequestBody(required = false) CartCheckoutBody body
    ) {
        Long customerId = customerService.getCustomerIdByEmail(principal.getName());
        return cartService.placeOrder(customerId, idempotencyKey, body == null ? CartExpectation.LEGACY
                : new CartExpectation(body.expectedCartId(), body.expectedCartVersion()));
    }
}
