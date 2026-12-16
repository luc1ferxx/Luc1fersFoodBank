package io.github.luc1ferxx.foodbank.service;


import io.github.luc1ferxx.foodbank.entity.CartEntity;
import io.github.luc1ferxx.foodbank.exception.BadRequestException;
import io.github.luc1ferxx.foodbank.exception.ConflictException;


/**
 * The cart snapshot the caller saw. Always look up and lock the authenticated customer's cart first.
 * A supplied ID is a precondition, never a means of selecting a cart.
 */
public record CartExpectation(String cartId, Long version) {

    public static final CartExpectation LEGACY = new CartExpectation(null, null);

    public CartExpectation {
        if (version != null && (version < 0 || version > 9007199254740991L)) {
            throw new BadRequestException("Invalid expected_cart_version");
        }
        if (cartId != null) {
            if (version == null || !cartId.matches("[1-9][0-9]{0,18}")) {
                throw new BadRequestException("Supply a positive decimal expected_cart_id and expected_cart_version");
            }
            try {
                Long.parseLong(cartId);
            } catch (NumberFormatException overflow) {
                throw new BadRequestException("Invalid expected_cart_id");
            }
        }
    }


    /** Only checkouts used a version without an ID before the pair was introduced. */
    public static CartExpectation edit(String id, Long version) {
        if (version != null && id == null) {
            throw new BadRequestException("expected_cart_id is required with expected_cart_version");
        }
        return new CartExpectation(id, version);
    }


    /** Reject empty query parameters instead of treating those as a legacy unconditional delete. */
    public static CartExpectation deletion(String id, String version) {
        if (version == null) {
            return edit(id, null);
        }
        if (!version.matches("[0-9]{1,16}")) {
            throw new BadRequestException("Invalid expected_cart_version");
        }
        return edit(id, Long.parseLong(version));
    }


    void checkIdentity(CartEntity locked) {
        if (cartId != null && (locked == null || !cartId.equals(locked.id().toString()))) {
            throw new ConflictException(CartService.CART_CHANGED, "This cart belongs to another session. Reload it.");
        }
    }


    /** A successful replay is resolved before this check. Its original version has already advanced. */
    void checkVersion(CartEntity locked) {
        if (version != null && version != locked.cartVersion()) {
            throw new ConflictException(CartService.CART_CHANGED, "Your cart changed. Review it before trying again.");
        }
    }
}
