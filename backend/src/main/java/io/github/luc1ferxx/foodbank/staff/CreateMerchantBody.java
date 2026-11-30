package io.github.luc1ferxx.foodbank.staff;


import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;


/**
 * POST /admin/merchants. Email, password and names are validated like POST /signup.
 */
public record CreateMerchantBody(
        @Email
        @NotBlank
        String email,
        @NotBlank
        String password,
        @Size(max = 100)
        @Pattern(regexp = "[^\\p{Cntrl}]*", message = "must not contain control characters")
        String firstName,
        @Size(max = 100)
        @Pattern(regexp = "[^\\p{Cntrl}]*", message = "must not contain control characters")
        String lastName,
        @NotNull
        Long restaurantId
) {
}
