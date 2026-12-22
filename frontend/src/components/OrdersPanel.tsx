import { type ReactNode, useId, useState } from "react";
import type { AfterSalesCase, EligibleOrder, Order } from "../api/dto";
import { type AfterSalesState, caseTarget, orderTarget } from "../hooks/useAfterSales";
import { useNow } from "../hooks/useNow";
import { CANCELLABLE_STATUSES, type OrdersState } from "../hooks/useOrders";
import { failureCopy } from "../lib/commandFailure";
import { formatDateTime, formatMoney, timeLeft } from "../lib/format";
import { CUSTOMER_ORDER_STATUS_LABELS, orderLabel, orderReasonCopy } from "../lib/labels";
import { AfterSalesCaseView, AutomaticRefund } from "./AfterSalesCaseView";
import { AfterSalesRequestForm } from "./AfterSalesRequestForm";
import { Alert } from "./Alert";
import { OrderHistory } from "./OrderHistory";

/** How often an offered request checks its window: coarse, since the card shows no countdown. */
const REQUEST_WINDOW_CHECK_MS = 60_000;

/**
 * "Request a refund" with the end of the order's request window, until that end by the
 * browser's clock: nothing reads the overview again then. The backend still decides, and
 * refuses a late request with a 409.
 */
function RequestRefundAction({
  eligible,
  onRequest,
}: {
  eligible: EligibleOrder;
  onRequest: () => void;
}) {
  const now = useNow(REQUEST_WINDOW_CHECK_MS);
  if (timeLeft(eligible.request_deadline, now) === null) {
    return null;
  }
  return (
    <div className="after-sales__actions">
      <button className="ghost-button" type="button" onClick={onRequest}>
        {eligible.attempt_no > 1 ? "Request a refund again (1 left)" : "Request a refund"}
      </button>
      <span className="quiet-copy">Until {formatDateTime(eligible.request_deadline)}</span>
    </div>
  );
}

/**
 * The after-sales part of an order card: the automatic refund of a cancelled paid
 * order, the customer's refund requests (newest first), and "Request a refund" while
 * the order is open to one (`eligible`), the second time with "1 left". A refused
 * request's error stays on the card when the order is no longer offered (its form is
 * gone), until the next request; closing the form drops it.
 */
function OrderAfterSales({
  order,
  cases,
  eligible,
  afterSales,
}: {
  order: Order;
  cases: AfterSalesCase[];
  eligible: EligibleOrder | undefined;
  afterSales: AfterSalesState;
}) {
  // The attempt whose form is open. A request whose answer was lost may have gone through: the
  // next attempt is another one then, so this form and its error go.
  const [requesting, setRequesting] = useState<number | null>(null);
  const label = orderLabel(order);
  const target = orderTarget(order.id);
  const attempt =
    eligible?.attempt_no ?? cases.filter((item) => item.kind === "CUSTOMER_REQUEST").length + 1;
  const error = failureCopy(afterSales.errors.get(target), String(attempt));

  return (
    <>
      {cases.map((afterSalesCase) => {
        if (afterSalesCase.kind === "ORDER_CANCELLED") {
          return <AutomaticRefund key={afterSalesCase.id} afterSalesCase={afterSalesCase} />;
        }
        const caseKey = caseTarget(afterSalesCase.id);
        return (
          <AfterSalesCaseView
            key={afterSalesCase.id}
            afterSalesCase={afterSalesCase}
            label={label}
            pending={afterSales.pending.get(caseKey)}
            error={failureCopy(afterSales.errors.get(caseKey), afterSalesCase.status)}
            onAcceptOffer={() => void afterSales.acceptOffer(afterSalesCase)}
            onDeclineOffer={() => void afterSales.declineOffer(afterSalesCase)}
            onEscalate={(note) => afterSales.escalate(afterSalesCase, note)}
            onWithdraw={() => afterSales.withdraw(afterSalesCase)}
          />
        );
      })}
      {eligible && requesting === eligible.attempt_no ? (
        <AfterSalesRequestForm
          order={order}
          attemptNo={eligible.attempt_no}
          pending={afterSales.pending.has(target)}
          error={error}
          onSubmit={(draft) => {
            void afterSales.open(order, eligible.attempt_no, draft).then((done) => {
              if (done) {
                setRequesting(null);
              }
            });
          }}
          onCancel={() => {
            setRequesting(null);
            afterSales.dismissError(target);
          }}
        />
      ) : eligible ? null : (
        // A 409 reads the overview again, which may no longer offer the order (its window closed).
        <Alert tone="danger">{error}</Alert>
      )}
      {eligible && requesting !== eligible.attempt_no ? (
        <RequestRefundAction
          eligible={eligible}
          onRequest={() => {
            setRequesting(eligible.attempt_no);
            afterSales.dismissError(target);
          }}
        />
      ) : null}
    </>
  );
}

function OrderCard({
  order,
  canceling,
  cancelError,
  onCancel,
  children,
}: {
  order: Order;
  canceling: boolean;
  cancelError: string;
  onCancel: (order: Order) => Promise<void>;
  children: ReactNode;
}) {
  const cancellable = CANCELLABLE_STATUSES.has(order.status);
  const [showHistory, setShowHistory] = useState(false);
  const historyId = useId();

  return (
    <article className="order-card">
      <div className="order-card__top">
        <div>
          <p className="section-kicker">{orderLabel(order)}</p>
          <h3>{formatMoney(order.total_price, order.currency)}</h3>
        </div>
        <span className={`status-badge status-badge--${order.status}`}>
          {CUSTOMER_ORDER_STATUS_LABELS[order.status]}
        </span>
      </div>
      <p>{formatDateTime(order.created_at)}</p>
      <ul>
        {order.items.map((item) => (
          <li key={item.id}>
            {item.quantity} x {item.menu_item_name}
          </li>
        ))}
      </ul>
      {order.cancel_reason ? <p>{orderReasonCopy(order.cancel_reason)}</p> : null}
      <div className="order-card__actions">
        <button
          className="ghost-button"
          type="button"
          disabled={!cancellable || canceling}
          onClick={() => onCancel(order)}
        >
          {canceling ? "Cancelling..." : cancellable ? "Cancel order" : "Cancel unavailable"}
        </button>
        <button
          className="ghost-button"
          type="button"
          aria-expanded={showHistory}
          aria-controls={showHistory ? historyId : undefined}
          onClick={() => setShowHistory((shown) => !shown)}
        >
          {showHistory ? "Hide status history" : "Status history"}
        </button>
      </div>
      <Alert tone="danger">{cancelError}</Alert>
      {showHistory ? (
        <OrderHistory
          id={historyId}
          orderId={order.id}
          label={orderLabel(order)}
          status={order.status}
        />
      ) : null}
      {children}
    </article>
  );
}

export function OrdersPanel({
  signedIn,
  orders,
  afterSales,
}: {
  signedIn: boolean;
  orders: OrdersState;
  afterSales: AfterSalesState;
}) {
  return (
    <section className="panel-body" aria-label="Order history">
      <div className="panel-heading">
        <p className="section-kicker">Order history</p>
        <h2>Your orders, newest first</h2>
        <button
          className="ghost-button"
          type="button"
          disabled={!signedIn || orders.loading}
          onClick={() => {
            void orders.reload();
            afterSales.reload();
          }}
        >
          Refresh
        </button>
      </div>
      {!signedIn ? (
        <div className="empty-state">Sign in to view order history.</div>
      ) : (
        <>
          <Alert tone="danger">{orders.error}</Alert>
          <Alert tone="danger">{afterSales.error}</Alert>
          {orders.loading || (!orders.loaded && !orders.error) ? (
            <div className="loading-row">Loading orders...</div>
          ) : null}
          {!orders.loaded ? null : orders.orders.length === 0 ? (
            <div className="empty-state">No orders have been placed yet.</div>
          ) : (
            <div className="order-list">
              {orders.orders.map((order) => (
                <OrderCard
                  key={order.id}
                  order={order}
                  canceling={orders.canceling.has(order.id)}
                  cancelError={orders.cancelErrorOf(order)}
                  onCancel={orders.cancel}
                >
                  <OrderAfterSales
                    order={order}
                    cases={afterSales.cases.filter((item) => item.order_id === order.id)}
                    eligible={afterSales.eligibleOrders.find((item) => item.order_id === order.id)}
                    afterSales={afterSales}
                  />
                </OrderCard>
              ))}
            </div>
          )}
        </>
      )}
    </section>
  );
}
