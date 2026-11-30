package io.github.luc1ferxx.foodbank.model;


import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;


public record RegisterBody(
        @Email
        @NotBlank
        String email,
        @NotBlank
        String password,
        @Size(max = 100)
        String firstName,
        @Size(max = 100)
        String lastName
) {
}
