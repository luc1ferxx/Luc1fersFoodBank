package io.github.luc1ferxx.foodbank.messaging;


import java.nio.charset.StandardCharsets;


/** Correlates a consumer failure with a single send, without changing a published event or its identity. */
public record ReplayReference(long id, int attempt) {
    public static final String HEADER = "onlineorder-dlt-replay";


    public byte[] encode() {
        return (id + ":" + attempt).getBytes(StandardCharsets.US_ASCII);
    }


    /** Malformed metadata must never stall the dead-letter partition. */
    public static ReplayReference decode(byte[] bytes) {
        if (bytes == null || bytes.length > 30) {
            return null;
        }
        String value = new String(bytes, StandardCharsets.US_ASCII);
        int split = value.indexOf(':');
        if (split <= 0) {
            return null;
        }
        try {
            long id = Long.parseLong(value, 0, split, 10);
            int attempt = Integer.parseInt(value, split + 1, value.length(), 10);
            return id > 0 && attempt > 0 ? new ReplayReference(id, attempt) : null;
        } catch (NumberFormatException ex) {
            return null;
        }
    }
}
