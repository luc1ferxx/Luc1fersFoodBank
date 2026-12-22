import type { AfterSalesState } from "../hooks/useAfterSales";
import type { CartState } from "../hooks/useCart";
import type { CheckoutState } from "../hooks/useCheckout";
import type { NotificationsState } from "../hooks/useNotifications";
import type { OrdersState } from "../hooks/useOrders";
import { CartPanel } from "./CartPanel";
import { ErrorBoundary } from "./ErrorBoundary";
import { NotificationsPanel } from "./NotificationsPanel";
import { OrdersPanel } from "./OrdersPanel";

export type OperationsTab = "cart" | "orders" | "notifications";

interface OperationsPanelProps {
  activePanel: OperationsTab;
  onPanelChange: (panel: OperationsTab) => void;
  signedIn: boolean;
  cart: CartState;
  checkout: CheckoutState;
  orders: OrdersState;
  afterSales: AfterSalesState;
  notifications: NotificationsState;
}

export function OperationsPanel({
  activePanel,
  onPanelChange,
  signedIn,
  cart,
  checkout,
  orders,
  afterSales,
  notifications,
}: OperationsPanelProps) {
  const tabs: [OperationsTab, string][] = [
    ["cart", cart.recovery ? "Cart" : `Cart (${cart.itemCount})`],
    ["orders", "Orders"],
    ["notifications", `Notifications (${notifications.notifications.length})`],
  ];

  return (
    <section className="operations-panel" id="operations-panel">
      <div className="panel-tabs" role="group" aria-label="Customer operations">
        {tabs.map(([key, label]) => (
          <button
            className={activePanel === key ? "active" : ""}
            key={key}
            type="button"
            aria-pressed={activePanel === key}
            onClick={() => onPanelChange(key)}
          >
            {label}
          </button>
        ))}
      </div>

      <ErrorBoundary key={activePanel} label="This panel">
        {activePanel === "cart" ? (
          <CartPanel signedIn={signedIn} cart={cart} checkout={checkout} />
        ) : null}
        {activePanel === "notifications" ? (
          <NotificationsPanel signedIn={signedIn} notifications={notifications} />
        ) : null}
      </ErrorBoundary>
      {/* Stays mounted: a refund request being written survives a look at another tab. */}
      <div hidden={activePanel !== "orders"}>
        <ErrorBoundary label="This panel">
          <OrdersPanel signedIn={signedIn} orders={orders} afterSales={afterSales} />
        </ErrorBoundary>
      </div>
    </section>
  );
}
