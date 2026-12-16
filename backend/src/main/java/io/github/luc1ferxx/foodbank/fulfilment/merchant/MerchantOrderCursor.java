package io.github.luc1ferxx.foodbank.fulfilment.merchant;


import io.github.luc1ferxx.foodbank.exception.BadRequestException;


import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.util.Base64;


/**
 * The last row's immutable sort key, scoped to its restaurant and filter. It still works when that
 * row has left the queue. The cursor is a position only: every query uses the authenticated merchant's
 * restaurant id and the request filter, never values taken from a token.
 */
record MerchantOrderCursor(boolean undated, LocalDateTime at, long id) {

    static String encode(String status, MerchantOrderEntity order) {
        boolean queue = "PAID".equals(status);
        boolean undated = queue && order.acceptBy() == null;
        LocalDateTime at = queue ? (undated ? order.createdAt() : order.acceptBy()) : order.paidAt();
        String key = order.restaurantId() + "|" + status + "|" + (undated ? "1" : "0") + "|" + at + "|" + order.id();
        return Base64.getUrlEncoder().withoutPadding().encodeToString(key.getBytes(StandardCharsets.UTF_8));
    }


    static MerchantOrderCursor decode(String cursor, Long restaurantId, String status) {
        if (cursor == null) {
            return null;
        }
        if (cursor.length() <= 160) {
            try {
                String key = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
                String[] fields = key.split("\\|", -1);
                if (fields.length == 5 && fields[0].equals(restaurantId.toString())
                        && fields[1].equals(String.valueOf(status))
                        && ("0".equals(fields[2]) || ("PAID".equals(status) && "1".equals(fields[2])))) {
                    LocalDateTime at = LocalDateTime.parse(fields[3]);
                    long id = Long.parseLong(fields[4]);
                    if (id > 0 && at.getYear() > 0 && at.getYear() <= 9999) {
                        return new MerchantOrderCursor("1".equals(fields[2]), at, id);
                    }
                }
            } catch (IllegalArgumentException | DateTimeException ignored) {
                // Invalid base64, id or timestamp: return the same response as a mismatched restaurant/filter.
            }
        }
        throw new BadRequestException("Invalid merchant orders cursor");
    }
}
