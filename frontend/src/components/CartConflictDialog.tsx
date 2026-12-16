import type { Restaurant } from "../api/dto";
import type { CartState } from "../hooks/useCart";
import { ConfirmDialog } from "./ConfirmDialog";

/**
 * A confirmed restaurant switch replaces the displayed cart in one guarded POST.
 * Wait for an in-flight checkout to finish before accepting confirmation.
 */
export function CartConflictDialog({
  cart,
  restaurants,
  checkoutPending,
}: {
  cart: CartState;
  restaurants: readonly Restaurant[];
  checkoutPending: boolean;
}) {
  const { conflict } = cart;

  if (!conflict) {
    return null;
  }

  const cartRestaurant = restaurants.find((restaurant) => restaurant.id === cart.cartRestaurantId);

  return (
    <ConfirmDialog
      title="Start a new cart?"
      confirmLabel="Clear cart & add"
      pendingLabel="Switching restaurants..."
      pending={cart.conflictPending}
      confirmDisabled={checkoutPending}
      error={cart.conflictError}
      onConfirm={() => {
        if (!checkoutPending) {
          void cart.resolveConflict();
        }
      }}
      onCancel={cart.dismissConflict}
    >
      <p>
        Your cart has items from <strong>{cartRestaurant?.name ?? "another restaurant"}</strong>. An
        order goes to one restaurant, so clear the cart and add{" "}
        <strong>{conflict.item.name}</strong>?
      </p>
      {checkoutPending ? <p>Your checkout is still running. Wait for it to finish.</p> : null}
    </ConfirmDialog>
  );
}
