package io.github.luc1ferxx.foodbank.model;


import java.util.List;


public record RestaurantDto(
        Long id,
        String name,
        String address,
        String phone,
        String imageUrl,
        String currency,
        List<MenuItemDto> menuItems
) {


    public RestaurantDto(CatalogRestaurantDto restaurant, List<MenuItemDto> menuItems) {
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
