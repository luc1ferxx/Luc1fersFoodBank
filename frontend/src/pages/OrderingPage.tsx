import { useCallback, useEffect, useRef } from "react";
import type { OrderNotification } from "../api/dto";
import { AuthPanel } from "../components/AuthPanel";
import { CartConflictDialog } from "../components/CartConflictDialog";
import { ErrorBoundary } from "../components/ErrorBoundary";
import { OperationsPanel, type OperationsTab } from "../components/OperationsPanel";
import { RestaurantBrowser } from "../components/RestaurantBrowser";
import { useAfterSales } from "../hooks/useAfterSales";
import { useCart } from "../hooks/useCart";
import { useCheckout } from "../hooks/useCheckout";
import type { MenuBrowser } from "../hooks/useMenu";
import { useNotifications } from "../hooks/useNotifications";
import { useOrders } from "../hooks/useOrders";
import type { Session } from "../hooks/useSession";

interface OrderingPageProps {
  session: Session;
  menu: MenuBrowser;
  searchValue: string;
  onSearchChange: (value: string) => void;
  activePanel: OperationsTab;
  onPanelChange: (panel: OperationsTab) => void;
  /** False while another workspace is shown; the page stays mounted, hidden. */
  active: boolean;
}

// Only these change the refund cases or the orders open to a request.
const changesAfterSales = ({ event_type: type }: OrderNotification) =>
  type === "order.completed" || type === "order.cancelled" || type.startsWith("aftersales.");

/**
 * Everything that belongs to one session. App renders it inside a shell keyed by
 * the user, so signing in, signing out, or an expired session remounts it with empty
 * cart, order, notification, and checkout state instead of resetting each piece by
 * hand. Switching to another workspace only hides it: the checkout, cancel and
 * after-sales Idempotency-Keys of a failed attempt must survive for the retry.
 */
export function OrderingPage({
  session,
  menu,
  searchValue,
  onSearchChange,
  activePanel,
  onPanelChange,
  active,
}: OrderingPageProps) {
  const { user, requireSession } = session;
  const signedIn = Boolean(user);

  const cart = useCart(user, requireSession);
  const { refresh: refreshCart } = cart;
  // A notification the previous read did not bring can change the orders: read them again,
  // and the refund cases too when one may change them or the read may have missed some.
  // Set once the order and after-sales hooks below exist; they need the notification
  // refresh themselves.
  const reloadOrderViewsRef = useRef<(afterSalesToo: boolean) => void>(() => {});
  const onNewNotifications = useCallback(
    (fresh: OrderNotification[], mayHaveMissed: boolean) =>
      reloadOrderViewsRef.current(mayHaveMissed || fresh.some(changesAfterSales)),
    [],
  );
  const notifications = useNotifications(user, { shown: active, onNewNotifications });
  const { load: loadNotifications } = notifications;
  const refreshNotifications = useCallback(() => {
    void loadNotifications();
  }, [loadNotifications]);
  const afterSales = useAfterSales(user, { shown: active, onChanged: refreshNotifications });
  const { reload: reloadAfterSales } = afterSales;
  // A cancelled paid order gets its automatic refund: show it with the order.
  const refreshAfterOrderChange = useCallback(() => {
    refreshNotifications();
    reloadAfterSales();
  }, [refreshNotifications, reloadAfterSales]);
  const orders = useOrders(user, { onOrderChanged: refreshAfterOrderChange });
  const { load: loadOrders } = orders;

  useEffect(() => {
    reloadOrderViewsRef.current = (afterSalesToo) => {
      void loadOrders();
      if (afterSalesToo) {
        reloadAfterSales();
      }
    };
  }, [loadOrders, reloadAfterSales]);

  const refreshOrderViews = useCallback(() => {
    void loadOrders();
    void loadNotifications();
  }, [loadOrders, loadNotifications]);

  // Shown again after another workspace: the data may have moved on meanwhile (an
  // admin changed an order, say), so read it again. The retry keys are untouched.
  const wasActive = useRef(active);
  useEffect(() => {
    if (active && !wasActive.current && user) {
      void refreshCart();
      void loadOrders();
      void loadNotifications();
      reloadAfterSales();
    }
    wasActive.current = active;
  }, [active, user, refreshCart, loadOrders, loadNotifications, reloadAfterSales]);

  const checkout = useCheckout({
    user,
    cart: cart.cart,
    refreshCart: cart.refreshLatest,
    onCheckedOut: refreshOrderViews,
    requireSession,
  });

  return (
    <main className="mvp-grid">
      {signedIn ? (
        <a
          className="ghost-button jump-link"
          href="#operations-panel"
          onClick={() => onPanelChange("cart")}
        >
          {cart.recovery ? "Cart" : `Cart (${cart.itemCount})`}
        </a>
      ) : (
        <a className="ghost-button jump-link" href="#auth-panel">
          Login or signup
        </a>
      )}
      <ErrorBoundary label="The menu">
        <RestaurantBrowser
          menu={menu}
          searchValue={searchValue}
          onSearchChange={onSearchChange}
          signedIn={signedIn}
          cart={cart}
          cartShown={activePanel === "cart"}
        />
        {active ? (
          <CartConflictDialog
            cart={cart}
            restaurants={menu.restaurants}
            checkoutPending={checkout.pending}
          />
        ) : null}
      </ErrorBoundary>

      <aside className="side-workbench" aria-label="Account and order tools">
        <AuthPanel session={session} />
        <OperationsPanel
          activePanel={activePanel}
          onPanelChange={onPanelChange}
          signedIn={signedIn}
          cart={cart}
          checkout={checkout}
          orders={orders}
          afterSales={afterSales}
          notifications={notifications}
        />
      </aside>
    </main>
  );
}
