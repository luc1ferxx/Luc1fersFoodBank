import { useMemo } from "react";
import type { MenuItem } from "../api/dto";
import type { CartState } from "../hooks/useCart";
import type { MenuBrowser } from "../hooks/useMenu";
import { Alert } from "./Alert";
import { MediaImage } from "./MediaImage";
import { MenuCard } from "./MenuCard";

const matchesSearch = (item: MenuItem, keyword: string) =>
  `${item.name} ${item.description || ""}`.toLowerCase().includes(keyword);

interface RestaurantBrowserProps {
  menu: MenuBrowser;
  searchValue: string;
  onSearchChange: (value: string) => void;
  signedIn: boolean;
  cart: CartState;
  /** The Cart tab, which shows the cart's error itself, is open. */
  cartShown: boolean;
}

export function RestaurantBrowser({
  menu,
  searchValue,
  onSearchChange,
  signedIn,
  cart,
  cartShown,
}: RestaurantBrowserProps) {
  const {
    restaurants,
    restaurantsLoading,
    restaurantsError,
    reloadRestaurants,
    selectedRestaurantId,
    selectedRestaurant,
    selectRestaurant,
    menuItems,
    menuLoading,
    menuError,
    reloadMenu,
  } = menu;

  const filteredMenuItems = useMemo(() => {
    const keyword = searchValue.trim().toLowerCase();
    return keyword ? menuItems.filter((item) => matchesSearch(item, keyword)) : menuItems;
  }, [menuItems, searchValue]);

  // A card's error shows on the card; one whose card is not on screen (another
  // restaurant, filtered out, or the menu still loading) shows above the menu instead.
  const offScreenErrors = useMemo(() => {
    const shown = new Set(menuLoading ? [] : filteredMenuItems.map((item) => item.id));
    return cart.menuItemErrorList.filter((notice) => !shown.has(notice.menuItemId));
  }, [cart.menuItemErrorList, filteredMenuItems, menuLoading]);

  return (
    <section className="primary-workspace" aria-label="Restaurant and menu browsing">
      <div className="workspace-header">
        <div>
          <p className="section-kicker">Restaurant directory</p>
          <h2>Choose a restaurant, then add dishes to your cart.</h2>
        </div>
        <label className="search-box">
          <span>Search menu</span>
          <input
            type="search"
            value={searchValue}
            placeholder="Dish name or description"
            onChange={(event) => onSearchChange(event.target.value)}
          />
        </label>
      </div>

      {restaurantsLoading ? (
        <div className="loading-row">Loading restaurants...</div>
      ) : restaurantsError ? (
        <>
          <Alert tone="danger">{restaurantsError}</Alert>
          <button className="ghost-button" type="button" onClick={reloadRestaurants}>
            Try again
          </button>
        </>
      ) : restaurants.length === 0 ? (
        <div className="empty-state">No restaurants are available right now.</div>
      ) : (
        <div className="restaurant-rail" role="group" aria-label="Restaurants">
          {restaurants.map((restaurant) => (
            <button
              className={`restaurant-button ${restaurant.id === selectedRestaurantId ? "restaurant-button--active" : ""}`}
              key={restaurant.id}
              type="button"
              aria-pressed={restaurant.id === selectedRestaurantId}
              onClick={() => selectRestaurant(restaurant.id)}
            >
              <span>{restaurant.name}</span>
              <small>{restaurant.phone || "No phone listed"}</small>
            </button>
          ))}
        </div>
      )}

      {selectedRestaurant ? (
        <article className="restaurant-summary">
          <div className="restaurant-summary__media">
            <MediaImage src={selectedRestaurant.image_url} alt={selectedRestaurant.name} />
          </div>
          <div>
            <p className="section-kicker">Selected restaurant</p>
            <h3>{selectedRestaurant.name}</h3>
            <p>{selectedRestaurant.address || "Address unavailable"}</p>
            <div className="meta-row">
              <span>{selectedRestaurant.phone || "No phone"}</span>
              {menuItems.length ? (
                <span>
                  {menuItems.length} {menuItems.length === 1 ? "dish" : "dishes"}
                </span>
              ) : null}
              {searchValue ? <span>{filteredMenuItems.length} matches</span> : null}
            </div>
          </div>
        </article>
      ) : null}

      <Alert tone="danger">{cartShown ? "" : cart.error}</Alert>
      {offScreenErrors.map((notice) => (
        <Alert key={notice.menuItemId} tone="danger">
          {notice.message.includes(notice.name)
            ? notice.message
            : `${notice.name}: ${notice.message}`}
        </Alert>
      ))}
      {menuLoading ? (
        <div className="loading-row">Loading menu...</div>
      ) : menuError ? (
        <>
          <Alert tone="danger">{menuError}</Alert>
          <button className="ghost-button" type="button" onClick={reloadMenu}>
            Try again
          </button>
        </>
      ) : !selectedRestaurant ? null : filteredMenuItems.length === 0 ? (
        <div className="empty-state">
          {searchValue ? "No menu items match this search." : "No menu items are listed."}
        </div>
      ) : (
        <div className="menu-grid">
          {filteredMenuItems.map((item) => (
            <MenuCard
              key={item.id}
              item={item}
              signedIn={signedIn}
              quantity={cart.itemsByMenuId.get(item.id)?.quantity ?? 0}
              disabled={(signedIn && !cart.cart.cart_id) || cart.recovery !== null}
              busy={cart.busy}
              error={cart.menuItemErrors.get(item.id)}
              onAdd={cart.addItem}
              onDecrease={cart.decreaseItem}
            />
          ))}
        </div>
      )}
    </section>
  );
}
