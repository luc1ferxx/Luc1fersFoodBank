package io.github.luc1ferxx.foodbank.service;


import io.github.luc1ferxx.foodbank.exception.BadRequestException;


/**
 * The Idempotency-Key check of every command that takes one: the checkouts, the order commands and the after-sales
 * commands, which all keep their keys in idempotency_requests.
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
}
