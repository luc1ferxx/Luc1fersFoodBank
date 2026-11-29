package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.service.IdempotencyKeys;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;


/**
 * The Idempotency-Key check that the checkouts, the order commands and the after-sales commands share.
 */
class IdempotencyKeysTests {

    @Test
    void normalize_shouldTrimAndRefuseAMissingOrLongKey() {
        Assertions.assertEquals("open-1", IdempotencyKeys.normalize("  open-1 "));
        Assertions.assertEquals("k".repeat(255), IdempotencyKeys.normalize("k".repeat(255)));
        // The limit is on the trimmed key.
        Assertions.assertEquals("k".repeat(255), IdempotencyKeys.normalize(" " + "k".repeat(255) + "\t"));
        for (String key : new String[]{null, "", "   "}) {
            BadRequestException missing = Assertions.assertThrows(BadRequestException.class,
                    () -> IdempotencyKeys.normalize(key));
            Assertions.assertEquals(BadRequestException.DEFAULT_CODE, missing.getCode());
            Assertions.assertEquals("Idempotency-Key header is required", missing.getMessage());
        }
        BadRequestException tooLong = Assertions.assertThrows(BadRequestException.class,
                () -> IdempotencyKeys.normalize("k".repeat(256)));
        Assertions.assertEquals(BadRequestException.DEFAULT_CODE, tooLong.getCode());
        Assertions.assertEquals("Idempotency-Key header must be 255 characters or fewer", tooLong.getMessage());
    }
}
