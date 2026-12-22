package io.github.luc1ferxx.foodbank.model;


import com.fasterxml.jackson.annotation.JsonIgnoreProperties;


import java.util.List;


public record RestaurantDto(
        Long id,
        String name,
        String address,
        String phone,
        String imageUrl,
        String currency,
        @JsonIgnoreProperties("restaurant_id")
        List<CatalogMenuItemDto> menuItems
) {


    public RestaurantDto(CatalogRestaurantDto restaurant, List<CatalogMenuItemDto> menuItems) {
        this(
                restaurant.id(),
                restaurant.name(),
                restaurant.address(),
                restaurant.phone(),
                restaurant.imageUrl(),
                restaurant.currency(),
                menuItems
        );
    }
}
