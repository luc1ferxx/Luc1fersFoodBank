package io.github.luc1ferxx.foodbank.model;


import io.github.luc1ferxx.foodbank.entity.MenuItemEntity;


import java.math.BigDecimal;


/**
 * A menu item as served by {@code GET /restaurant/{id}/menu} and cached per restaurant. Field names and order
 * match the {@link MenuItemEntity} JSON the endpoint returned before it was cached, so the client sees the
 * same shape, plus the {@code currency} of the price (its restaurant's). {@code GET /restaurants/menu} lists the
 * same records without {@code restaurant_id} ({@link RestaurantDto}). Changing the fields requires bumping the
 * {@code menu} cache key version.
 */
public record CatalogMenuItemDto(
        Long id,
        Long restaurantId,
        String name,
        String description,
        BigDecimal price,
        String currency,
        String imageUrl
) {


    public CatalogMenuItemDto(MenuItemEntity entity) {
        this(
                entity.id(),
                entity.restaurantId(),
                entity.name(),
                entity.description(),
                entity.price(),
                entity.currency(),
                entity.imageUrl()
        );
    }
}
