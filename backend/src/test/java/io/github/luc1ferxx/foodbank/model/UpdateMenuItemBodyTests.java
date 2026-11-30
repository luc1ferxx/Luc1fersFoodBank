package io.github.luc1ferxx.foodbank.model;


import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;


import java.math.BigDecimal;
import java.util.List;


/**
 * The bounds of a menu item's new price, 0.00 to 99,999,999.99. Hibernate Validator's {@code @Digits} computes the
 * integer digits as precision - scale in int, so an exponent near 2^31 wraps it negative and passes
 * {@code integer = 8}; {@code @DecimalMax} refuses those prices.
 */
class UpdateMenuItemBodyTests {

    private static final Validator VALIDATOR = Validation.buildDefaultValidatorFactory().getValidator();


    @ParameterizedTest
    @ValueSource(strings = {"1e2147483647", "1000e2147483647", "123456789012e2147483636"})
    void aPriceWhoseDigitsWrapAroundInt_shouldStillBeRefused(String price) {
        Assertions.assertEquals(List.of("price"), violatedProperties(price));
    }


    @ParameterizedTest
    @ValueSource(strings = {"0.00", "99999999.99"})
    void thePriceBounds_shouldBeValid(String price) {
        Assertions.assertEquals(List.of(), violatedProperties(price));
    }


    private static List<String> violatedProperties(String price) {
        return VALIDATOR.validate(new UpdateMenuItemBody(null, null, new BigDecimal(price))).stream()
                .map(ConstraintViolation::getPropertyPath)
                .map(Object::toString)
                .toList();
    }
}
