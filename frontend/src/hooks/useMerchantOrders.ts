import { useCallback, useState } from "react";
import { ApiError } from "../api/client";
import type { MerchantOrder, OrderStatus } from "../api/dto";
import {
  acceptMerchantOrder,
  getMerchantOrderPage,
  markMerchantOrderPreparing,
  rejectMerchantOrder,
} from "../api/endpoints";
import { type CommandFailure, commandFailure } from "../lib/commandFailure";
import { orderLabel } from "../lib/labels";
import { withEntry, withoutEntry } from "../lib/maps";
import { useLiveResource } from "./useLiveResource";
import { usePolling } from "./usePolling";

export const MERCHANT_POLL_MS = 15000;

const FORBIDDEN = 403;

export type MerchantStatusFilter = "ALL" | OrderStatus;
export type MerchantCommand = "accept" | "reject" | "preparing";

const COMMAND_COPY: Readonly<Record<MerchantCommand, { done: string; failed: string }>> = {
  accept: { done: "accepted", failed: "accept" },
  reject: { done: "rejected", failed: "reject" },
  preparing: { done: "marked as preparing", failed: "mark as preparing" },
};

const sendCommand = (orderId: number, command: MerchantCommand, reason: string) => {
  switch (command) {
    case "accept":
      return acceptMerchantOrder(orderId);
    case "reject":
      return rejectMerchantOrder(orderId, reason);
    case "preparing":
      return markMerchantOrderPreparing(orderId);
  }
};

/**
 * The merchant console's orders: GET /merchant/orders/page for the chosen status filter,
 * plus accept / reject / preparing. The list is read again on a `merchant.orders` signal
 * while the user's stream is open, at most once a second (`usePolling` folds a burst
 * into one read, and reads every 60 seconds then, in case a signal was lost), else
 * polled every 15 seconds, in both cases only while the tab is visible.
 * The badge and rows come from one response for each read; the backend counts after it
 * read the rows, so the badge can be one change ahead of the list. The cursor stays on a
 * refresh and resets when the merchant changes the filter or opens the queue.
 *
 * The commands are idempotent on the server (a repeat returns the order unchanged),
 * so a retry needs no Idempotency-Key. A command's result replaces the order on
 * screen and in the count at once and drops any read of either that started before
 * it; a 404 or 409 (the order moved on meanwhile, e.g. the customer cancelled)
 * re-reads the list.
 *
 * The backend re-checks the merchant account on every /merchant/** request and
 * answers 403 when it is deactivated (or not bound to a restaurant). A list read
 * that comes back 403 sets `forbidden`: polling stops, the raw 403 gives way to the
 * console's notice, and Refresh checks again. A command's 403 re-reads the list.
 */
export function useMerchantOrders() {
  const [filter, selectFilter] = useState<MerchantStatusFilter>("ALL");
  const [cursors, setCursors] = useState<readonly string[]>([]);
  const cursor = cursors.at(-1);
  const setFilter = (value: MerchantStatusFilter) => {
    selectFilter(value);
    setCursors([]);
  };
  const [polling, setPolling] = useState(true);
  const [pending, setPending] = useState<ReadonlyMap<number, MerchantCommand>>(new Map());
  const [commandErrors, setCommandErrors] = useState<ReadonlyMap<number, CommandFailure>>(
    new Map(),
  );
  const [notice, setNotice] = useState("");
  const fetchPage = useCallback(
    (_key: string, signal: AbortSignal) =>
      getMerchantOrderPage({ status: filter === "ALL" ? undefined : filter, cursor, signal }),
    [filter, cursor],
  );
  const orders = useLiveResource(
    `${filter}:${cursor ?? ""}`,
    fetchPage,
    "Unable to load the orders.",
  );
  const { reload, applyAndReload } = orders;
  const forbidden = orders.errorStatus === FORBIDDEN;
  const nextCursor = orders.data?.next_cursor;
  const nextPage = () => {
    if (nextCursor) {
      setCursors((current) => [...current, nextCursor]);
    }
  };
  const previousPage = () => setCursors((current) => current.slice(0, -1));

  // Polling a 403 would only repeat it; Refresh checks again.
  usePolling(reload, {
    enabled: polling && !forbidden,
    intervalMs: MERCHANT_POLL_MS,
    signalTopic: "merchant.orders",
  });

  const waiting = forbidden ? null : (orders.data?.waiting_count ?? null);

  const run = useCallback(
    (order: MerchantOrder, command: MerchantCommand, reason = ""): Promise<boolean> => {
      const orderId = order.order_id;
      const label = orderLabel({ id: orderId, order_no: order.order_no });
      setPending((current) => withEntry(current, orderId, command));
      setCommandErrors((current) => withoutEntry(current, orderId));
      setNotice("");

      return sendCommand(orderId, command, reason)
        .then((updated) => {
          applyAndReload((page) => {
            const wasWaiting = page.orders.some(
              (item) => item.order_id === updated.order_id && item.status === "PAID",
            );
            return {
              ...page,
              orders: page.orders.map((item) =>
                item.order_id === updated.order_id ? updated : item,
              ),
              waiting_count: wasWaiting ? Math.max(0, page.waiting_count - 1) : page.waiting_count,
            };
          });
          setNotice(`${label} ${COMMAND_COPY[command].done}.`);
          return true;
        })
        .catch((requestError: unknown) => {
          setCommandErrors((current) =>
            withEntry(
              current,
              orderId,
              commandFailure(
                requestError,
                `Unable to ${COMMAND_COPY[command].failed} ${label}.`,
                order.status,
              ),
            ),
          );
          if (
            requestError instanceof ApiError &&
            (requestError.status === 404 ||
              requestError.status === 409 ||
              requestError.status === FORBIDDEN)
          ) {
            reload();
          }
          return false;
        })
        .finally(() => {
          setPending((current) => withoutEntry(current, orderId));
        });
    },
    [applyAndReload, reload],
  );

  const accept = useCallback((order: MerchantOrder) => run(order, "accept"), [run]);
  const markPreparing = useCallback((order: MerchantOrder) => run(order, "preparing"), [run]);
  const reject = useCallback(
    (order: MerchantOrder, reason: string) => run(order, "reject", reason),
    [run],
  );

  return {
    filter,
    setFilter,
    orders: orders.data?.orders ?? [],
    nextPage,
    previousPage,
    hasNext: Boolean(nextCursor),
    pageNumber: cursors.length + 1,
    loaded: orders.data !== null,
    loading: orders.loading,
    /** The list read came back 403: the account is deactivated (or not bound). */
    forbidden,
    /** How many orders wait for acceptance (PAID); null before it is known and while forbidden. */
    waiting,
    error: forbidden ? "" : orders.error,
    reload,
    polling,
    setPolling,
    pending,
    commandErrors,
    notice,
    accept,
    reject,
    markPreparing,
  };
}

export type MerchantOrdersState = ReturnType<typeof useMerchantOrders>;
