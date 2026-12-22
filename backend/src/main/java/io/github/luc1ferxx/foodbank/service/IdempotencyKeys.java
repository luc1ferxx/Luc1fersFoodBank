package io.github.luc1ferxx.foodbank.service;


import io.github.luc1ferxx.foodbank.exception.BadRequestException;


import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;


/**
 * The Idempotency-Key check and the request hash of every command that takes a key: the checkouts, the order commands
 * and the after-sales commands, which all keep both in idempotency_requests.
 */
public final class IdempotencyKeys {

    private static final int MAX_LENGTH = 255;

    private IdempotencyKeys() {
    }


    /**
     * The trimmed key.
     *
     * @throws BadRequestException when it is missing, blank or, once trimmed, longer than 255 characters
     */
    public static String normalize(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new BadRequestException("Idempotency-Key header is required");
        }
        String normalizedKey = idempotencyKey.trim();
        // A key of a few thousand characters can be too large for PostgreSQL's unique index on the key (a 500).
        if (normalizedKey.length() > MAX_LENGTH) {
            throw new BadRequestException("Idempotency-Key header must be 255 characters or fewer");
        }
        return normalizedKey;
    }


    /**
     * The SHA-256 of {@code text} in UTF-8, as lower-case hex. The result must not change between releases: a retry's
     * hash is compared with the stored one, and a valid retry would be answered 409.
     */
    public static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 is not available", ex);
        }
    }
}
