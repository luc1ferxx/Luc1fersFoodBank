import type { MenuItem } from "../api/dto";
import { formatMoney } from "../lib/format";
import { ignoreHeldEnter } from "../lib/heldKey";
import { ignoreStrayClick } from "../lib/strayClick";
import { Alert } from "./Alert";
import { MediaImage } from "./MediaImage";

interface MenuCardProps {
  item: MenuItem;
  signedIn: boolean;
  quantity: number;
  /** The cart is not loaded, or must be read again: nothing can be changed. */
  disabled: boolean;
  /** A cart command runs: a press is ignored, but the button keeps the keyboard focus. */
  busy: boolean;
  /** Why this card's last add or decrease failed, shown on the card the customer used. */
  error?: string | undefined;
  onAdd: (item: MenuItem) => void;
  onDecrease: (menuItemId: number) => void;
}

export function MenuCard({
  item,
  signedIn,
  quantity,
  disabled,
  busy,
  error,
  onAdd,
  onDecrease,
}: MenuCardProps) {
  const stepping = signedIn && quantity > 0;
  return (
    <article className="menu-card">
      <div className="menu-card__media">
        <MediaImage src={item.image_url} alt={item.name} />
        <span>{formatMoney(item.price, item.currency)}</span>
      </div>
      <div className="menu-card__body">
        <div>
          <h3>{item.name}</h3>
          <p>{item.description || "No description available."}</p>
        </div>

        <Alert tone="danger">{error}</Alert>

        <div className="menu-actions">
          <div
            className={stepping ? "stepper" : undefined}
            role={stepping ? "group" : undefined}
            aria-label={stepping ? `${item.name} quantity` : undefined}
            onKeyDown={ignoreHeldEnter}
            onClickCapture={ignoreStrayClick}
          >
            {stepping ? (
              <>
                <button
                  type="button"
                  disabled={disabled}
                  aria-disabled={busy}
                  onClick={() => onDecrease(item.id)}
                  aria-label={`Decrease ${item.name}`}
                >
                  -
                </button>
                <strong>{quantity}</strong>
              </>
            ) : null}
            {/* One element in both forms, so the first add does not take the keyboard focus away. */}
            <button
              className={stepping ? undefined : "primary-button"}
              type="button"
              disabled={disabled}
              aria-disabled={busy}
              onClick={() => onAdd(item)}
              aria-label={stepping ? `Increase ${item.name}` : undefined}
            >
              {stepping ? "+" : signedIn ? "Add to cart" : "Sign in to add"}
            </button>
          </div>
        </div>
      </div>
    </article>
  );
}
