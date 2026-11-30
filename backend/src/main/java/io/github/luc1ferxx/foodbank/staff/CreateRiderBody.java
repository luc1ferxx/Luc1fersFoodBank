package io.github.luc1ferxx.foodbank.staff;


import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;


/**
 * POST /admin/riders. Email, password and names are validated like POST /signup. The rider's display name is the
 * first and last name (the email when both are blank).
 */
public record CreateRiderBody(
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
        @Size(max = 40)
        String phone
) {
}
