package io.github.luc1ferxx.foodbank;


import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.service.IdempotencyKeys;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;


/**
 * The Idempotency-Key check and the request hash that the checkouts, the order commands and the after-sales commands
 * share.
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


    @Test
    void sha256_shouldBeTheLowerCaseHexDigestOfTheUtf8Bytes() {
        // printf 'José' | shasum -a 256. Stored hashes are compared with this one, so it must not change.
        Assertions.assertEquals("24c2ab65b7adab7e070ba05a00a3f3ae074e28b8bcdd59735b7107e7a538a551",
                IdempotencyKeys.sha256("José"));
    }
}
