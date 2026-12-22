import { type FormEvent, useId, useState } from "react";
import {
  AFTER_SALES_STATUSES,
  type CurrentUser,
  type MerchantBinding,
  type MerchantOrder,
  ORDER_STATUSES,
} from "../api/dto";
import { Alert } from "../components/Alert";
import { Countdown } from "../components/Countdown";
import { MerchantAfterSalesList } from "../components/MerchantAfterSalesList";
import {
  type MerchantAfterSalesFilter,
  useMerchantAfterSales,
} from "../hooks/useMerchantAfterSales";
import {
  type MerchantCommand,
  type MerchantOrdersState,
  type MerchantStatusFilter,
  useMerchantOrders,
} from "../hooks/useMerchantOrders";
import { failureCopy } from "../lib/commandFailure";
import { formatDateTime, formatMoney, lineTotal } from "../lib/format";
import {
  AFTER_SALES_STATUS_LABELS,
  ORDER_STATUS_LABELS,
  orderLabel,
  orderReasonCopy,
} from "../lib/labels";

const REJECT_REASON_MAX = 200;

// The inbox receives an order once it is paid, so "Placed" would never match one.
const FILTERS: readonly MerchantStatusFilter[] = [
  "ALL",
  ...ORDER_STATUSES.filter((status) => status !== "PLACED"),
];

const parseFilter = (value: string): MerchantStatusFilter =>
  FILTERS.find((filter) => filter === value) ?? "ALL";

const AFTER_SALES_FILTERS: readonly MerchantAfterSalesFilter[] = ["ALL", ...AFTER_SALES_STATUSES];

const parseAfterSalesFilter = (value: string): MerchantAfterSalesFilter =>
  AFTER_SALES_FILTERS.find((filter) => filter === value) ?? "ALL";

type MerchantSection = "orders" | "after-sales";

const SECTIONS: readonly [MerchantSection, string][] = [
  ["orders", "Orders"],
  ["after-sales", "After-sales"],
];

/** The notice about the login's restaurant binding that both sections show. */
function AccountNotices({ binding, locked }: { binding: MerchantBinding | null; locked: boolean }) {
  return (
    <Alert tone="neutral">
      {!binding
        ? "This login is not bound to a restaurant yet. Ask an admin to provision it."
        : locked
          ? "This merchant account is deactivated. Ask an admin to reactivate it."
          : ""}
    </Alert>
  );
}

const pendingCopy: Readonly<Record<MerchantCommand, string>> = {
  accept: "Accepting...",
  reject: "Rejecting...",
  preparing: "Updating...",
};

interface MerchantOrderCardProps {
  order: MerchantOrder;
  pending: MerchantCommand | undefined;
  /** The account cannot act (deactivated): the commands are shown but disabled. */
  locked: boolean;
  error: string;
  onAccept: (order: MerchantOrder) => Promise<boolean>;
  onReject: (order: MerchantOrder, reason: string) => Promise<boolean>;
  onPreparing: (order: MerchantOrder) => Promise<boolean>;
}

function MerchantOrderCard({
  order,
  pending,
  locked,
  error,
  onAccept,
  onReject,
  onPreparing,
}: MerchantOrderCardProps) {
  const [rejecting, setRejecting] = useState(false);
  const [reason, setReason] = useState("");
  const [reasonError, setReasonError] = useState("");
  const reasonId = useId();
  const busy = pending !== undefined || locked;
  const label = orderLabel({ id: order.order_id, order_no: order.order_no });

  const submitReject = async (event: FormEvent<HTMLFormElement>) => {
    event.preventDefault();
    const trimmed = reason.trim();
    if (!trimmed) {
      setReasonError("Give the customer a reason for the rejection.");
      return;
    }
    setReasonError("");
    if (await onReject(order, trimmed)) {
      setRejecting(false);
      setReason("");
    }
  };

  return (
    <article className="order-card console-card" aria-label={label}>
      <div className="order-card__top">
        <div>
          <p className="section-kicker">{label}</p>
          <h3>{formatMoney(order.total_price, order.currency)}</h3>
        </div>
        <span className={`status-badge status-badge--${order.status}`}>
          {ORDER_STATUS_LABELS[order.status]}
        </span>
      </div>
      <p>Paid {formatDateTime(order.paid_at)}</p>
      {order.status === "PAID" ? (
        <p>
          {order.accept_by ? (
            <Countdown deadline={order.accept_by} label="Accept" />
          ) : (
            "No recorded acceptance deadline"
          )}
        </p>
      ) : null}
      <ul>
        {order.items.map((item) => (
          <li key={item.menu_item_id}>
            {item.quantity} x {item.menu_item_name} ·{" "}
            {formatMoney(lineTotal(item.price, item.quantity), item.currency)}
          </li>
        ))}
      </ul>
      {order.cancel_reason ? <p>{orderReasonCopy(order.cancel_reason)}</p> : null}
      <Alert tone="danger">{error}</Alert>

      {order.status === "PAID" && !rejecting ? (
        <div className="order-card__actions">
          <button
            className="primary-button"
            type="button"
            disabled={busy}
            onClick={() => onAccept(order)}
          >
            {pending === "accept" ? pendingCopy.accept : "Accept"}
          </button>
          <button
            className="ghost-button"
            type="button"
            disabled={busy}
            onClick={() => setRejecting(true)}
          >
            Reject
          </button>
        </div>
      ) : null}

      {order.status === "PAID" && rejecting ? (
        <form className="stack-form reject-form" onSubmit={submitReject} noValidate>
          <label htmlFor={reasonId}>Reason for rejecting {label}</label>
          <input
            id={reasonId}
            value={reason}
            maxLength={REJECT_REASON_MAX}
            placeholder="Out of stock, closing early..."
            disabled={busy}
            onChange={(event) => setReason(event.target.value)}
          />
          <Alert tone="danger">{reasonError}</Alert>
          <div className="order-card__actions">
            <button
              className="ghost-button"
              type="button"
              disabled={busy}
              onClick={() => {
                setRejecting(false);
                setReasonError("");
              }}
            >
              Back
            </button>
            <button className="primary-button" type="submit" disabled={busy}>
              {pending === "reject" ? pendingCopy.reject : "Reject order"}
            </button>
          </div>
        </form>
      ) : null}

      {order.status === "ACCEPTED" ? (
        <div className="order-card__actions">
          <button
            className="primary-button"
            type="button"
            disabled={busy}
            onClick={() => onPreparing(order)}
          >
            {pending === "preparing" ? pendingCopy.preparing : "Mark preparing"}
          </button>
        </div>
      ) : null}

      {order.status === "PREPARING" ? (
        <p className="quiet-copy">Waiting for a rider to pick it up.</p>
      ) : null}
    </article>
  );
}

interface SectionProps {
  binding: MerchantBinding | null;
  restaurantName: string;
}

/** The orders of the login's restaurant and the merchant decisions. */
function MerchantOrdersSection({
  binding,
  restaurantName,
  merchant,
}: SectionProps & { merchant: MerchantOrdersState }) {
  // GET /me describes the account at sign-in; a 403 from /merchant/orders is newer, and
  // so is a list that loaded after an admin reactivated the account.
  const locked = merchant.forbidden || (!merchant.loaded && binding?.active === false);

  return (
    <>
      <div className="panel-heading">
        <div>
          <p className="section-kicker">Merchant console</p>
          <h2>{restaurantName} orders</h2>
        </div>
        <button
          className="ghost-button"
          type="button"
          disabled={merchant.loading}
          onClick={merchant.reload}
        >
          {merchant.loading ? "Refreshing..." : "Refresh"}
        </button>
      </div>

      <AccountNotices binding={binding} locked={locked} />

      <div className="console__toolbar">
        <label>
          Status
          <select
            value={merchant.filter}
            onChange={(event) => merchant.setFilter(parseFilter(event.target.value))}
          >
            {FILTERS.map((filter) => (
              <option key={filter} value={filter}>
                {filter === "ALL" ? "All orders" : ORDER_STATUS_LABELS[filter]}
              </option>
            ))}
          </select>
        </label>
        <label className="toggle-row">
          <input
            type="checkbox"
            checked={merchant.polling && !merchant.forbidden}
            disabled={merchant.forbidden}
            onChange={(event) => {
              merchant.setPolling(event.target.checked);
              // The next poll may be a minute away.
              if (event.target.checked) {
                merchant.reload();
              }
            }}
          />
          Auto-refresh
        </label>
        {merchant.waiting && (merchant.filter !== "PAID" || merchant.pageNumber > 1) ? (
          <button className="ghost-button" type="button" onClick={() => merchant.setFilter("PAID")}>
            Review queue
          </button>
        ) : null}
      </div>

      <Alert tone="danger">{merchant.error}</Alert>
      <Alert tone="success">{merchant.notice}</Alert>

      {!merchant.forbidden && (merchant.hasNext || merchant.pageNumber > 1) ? (
        <nav className="console__toolbar" aria-label="Order pages">
          <button
            className="ghost-button"
            type="button"
            disabled={merchant.loading || merchant.pageNumber === 1}
            onClick={merchant.previousPage}
          >
            Previous page
          </button>
          <span>Page {merchant.pageNumber}</span>
          <button
            className="ghost-button"
            type="button"
            disabled={merchant.loading || !merchant.hasNext}
            onClick={merchant.nextPage}
          >
            Next page
          </button>
        </nav>
      ) : null}

      {!merchant.loaded ? (
        merchant.error || merchant.forbidden || locked ? null : (
          <div className="loading-row">Loading orders...</div>
        )
      ) : merchant.orders.length === 0 ? (
        <div className="empty-state">
          {merchant.pageNumber > 1
            ? "No more orders on this page."
            : merchant.filter === "ALL"
              ? "No orders yet. Paid orders show up here."
              : `No ${ORDER_STATUS_LABELS[merchant.filter].toLowerCase()} orders.`}
        </div>
      ) : (
        <div className="order-list console__list">
          {merchant.orders.map((order) => (
            <MerchantOrderCard
              key={order.order_id}
              order={order}
              pending={merchant.pending.get(order.order_id)}
              locked={locked}
              error={failureCopy(merchant.commandErrors.get(order.order_id), order.status)}
              onAccept={merchant.accept}
              onReject={merchant.reject}
              onPreparing={merchant.markPreparing}
            />
          ))}
        </div>
      )}
    </>
  );
}

/**
 * The restaurant's refund requests and the merchant's one answer to each (ADR 0002 section
 * 12.3). Its Refresh also re-reads the orders behind the Orders tab's count, so a merchant
 * reactivated meanwhile gets that count (and its polling) back without leaving the tab.
 */
function MerchantAfterSalesSection({
  binding,
  restaurantName,
  onRefreshOrders,
}: SectionProps & { onRefreshOrders: () => void }) {
  const afterSales = useMerchantAfterSales();
  const locked = afterSales.forbidden || (!afterSales.loaded && binding?.active === false);

  return (
    <>
      <div className="panel-heading">
        <div>
          <p className="section-kicker">Merchant console</p>
          <h2>{restaurantName} refund requests</h2>
        </div>
        <button
          className="ghost-button"
          type="button"
          disabled={afterSales.loading}
          onClick={() => {
            afterSales.reload();
            onRefreshOrders();
          }}
        >
          {afterSales.loading ? "Refreshing..." : "Refresh"}
        </button>
      </div>

      <AccountNotices binding={binding} locked={locked} />

      <div className="console__toolbar">
        <label>
          Status
          <select
            value={afterSales.filter}
            onChange={(event) => afterSales.setFilter(parseAfterSalesFilter(event.target.value))}
          >
            {AFTER_SALES_FILTERS.map((filter) => (
              <option key={filter} value={filter}>
                {filter === "ALL" ? "All requests" : AFTER_SALES_STATUS_LABELS[filter]}
              </option>
            ))}
          </select>
        </label>
        <label className="toggle-row">
          <input
            type="checkbox"
            checked={afterSales.polling && !afterSales.forbidden}
            disabled={afterSales.forbidden}
            onChange={(event) => {
              afterSales.setPolling(event.target.checked);
              // The next poll may be a minute away.
              if (event.target.checked) {
                afterSales.reload();
              }
            }}
          />
          Auto-refresh
        </label>
      </div>

      <Alert tone="danger">{afterSales.error}</Alert>
      <Alert tone="success">{afterSales.notice}</Alert>

      {!afterSales.loaded ? (
        afterSales.error || afterSales.forbidden || locked ? null : (
          <div className="loading-row">Loading refund requests...</div>
        )
      ) : afterSales.cases.length === 0 ? (
        <div className="empty-state">
          {afterSales.filter === "ALL"
            ? "No refund requests. Customers' requests about completed orders show up here."
            : `No refund requests in "${AFTER_SALES_STATUS_LABELS[afterSales.filter]}".`}
        </div>
      ) : (
        <MerchantAfterSalesList
          cases={afterSales.cases}
          pending={afterSales.pending}
          commandErrors={afterSales.commandErrors}
          locked={locked}
          onAnswer={afterSales.answer}
        />
      )}
    </>
  );
}

/**
 * ROLE_MERCHANT: the orders of the login's restaurant and its refund requests. The orders
 * are read here and keep polling whichever section is shown, and the Orders tab counts
 * the PAID ones: a new order must not go unseen behind the After-sales tab until the
 * accept timeout cancels it. The refund requests are read and polled only while their
 * section is shown. The console holds no Idempotency-Keys (the merchant commands are
 * idempotent by state).
 */
export function MerchantConsole({ user }: { user: CurrentUser }) {
  const [section, setSection] = useState<MerchantSection>("orders");
  const merchant = useMerchantOrders();
  const waiting = merchant.waiting ?? 0;
  const binding = user.merchant;
  const restaurantName = binding?.restaurant_name ?? "Your restaurant";

  return (
    <main className="console">
      <section className="primary-workspace console__panel" aria-label="Merchant console">
        <div className="panel-tabs merchant-tabs" role="group" aria-label="Merchant sections">
          {SECTIONS.map(([key, label]) => {
            const counted = key === "orders" && waiting > 0;
            return (
              <button
                key={key}
                className={section === key ? "active" : ""}
                type="button"
                aria-pressed={section === key}
                aria-label={counted ? `${label}, ${waiting} to accept` : undefined}
                onClick={() => setSection(key)}
              >
                {label}
                {counted ? <span className="tab-badge">{waiting}</span> : null}
              </button>
            );
          })}
        </div>
        {section === "orders" ? (
          <MerchantOrdersSection
            binding={binding}
            restaurantName={restaurantName}
            merchant={merchant}
          />
        ) : (
          <MerchantAfterSalesSection
            binding={binding}
            restaurantName={restaurantName}
            onRefreshOrders={merchant.reload}
          />
        )}
      </section>
    </main>
  );
}
