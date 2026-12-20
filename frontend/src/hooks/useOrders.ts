import { useCallback, useEffect, useRef, useState } from "react";
import { ApiError, createIdempotencyKey, isAbortError } from "../api/client";
import type { CurrentUser, Order, OrderStatus } from "../api/dto";
import { cancelOrder, getOrders } from "../api/endpoints";
import { errorCopy, errorCopyWith } from "../lib/format";
import { useLatestRequest } from "./useLatestRequest";

export const CANCELLABLE_STATUSES: ReadonlySet<OrderStatus> = new Set<OrderStatus>([
  "PLACED",
  "PAID",
  "ACCEPTED",
]);

export function useOrders(
  user: CurrentUser | null,
  { onOrderChanged }: { onOrderChanged?: () => void } = {},
) {
  const [orders, setOrders] = useState<Order[]>([]);
  // Until a read answers, the panel shows neither orders nor an empty list.
  const [loaded, setLoaded] = useState(false);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [cancelingOrderId, setCancelingOrderId] = useState<number | null>(null);
  // One Idempotency-Key per order until its cancel succeeds, so retries are deduplicated.
  const cancelKeysRef = useRef(new Map<number, string>());
  const nextOrdersSignal = useLatestRequest();

  const load = useCallback(() => {
    const signal = nextOrdersSignal();
    return getOrders({ signal })
      .then((data) => {
        if (!signal.aborted) {
          setOrders(data);
          setLoaded(true);
          setError("");
        }
      })
      .catch((requestError: unknown) => {
        if (!signal.aborted && !isAbortError(requestError)) {
          setError(errorCopy(requestError, "Unable to load orders."));
        }
      });
  }, [nextOrdersSignal]);

  useEffect(() => {
    if (user) {
      void load();
    }
  }, [user, load]);

  const reload = useCallback(() => {
    setLoading(true);
    return load().finally(() => setLoading(false));
  }, [load]);

  const cancel = useCallback(
    (order: Order) => {
      if (!CANCELLABLE_STATUSES.has(order.status)) {
        return Promise.resolve();
      }

      const key = cancelKeysRef.current.get(order.id) ?? createIdempotencyKey();
      cancelKeysRef.current.set(order.id, key);
      setCancelingOrderId(order.id);
      setError("");

      return cancelOrder(order.id, key)
        .then((updatedOrder) => {
          cancelKeysRef.current.delete(order.id);
          setOrders((current) =>
            current.map((item) => (item.id === updatedOrder.id ? updatedOrder : item)),
          );
          // A read in flight (a new notification starts one) may predate the cancel:
          // reading again drops it, so it cannot put the order back as it was.
          void load();
          onOrderChanged?.();
        })
        .catch(async (requestError: unknown) => {
          if (requestError instanceof ApiError && requestError.status === 409) {
            // The order moved on meanwhile (the restaurant started it): read it as it is now.
            // The reason, in the customer's words, follows that read, which clears the error.
            await load();
            setError(errorCopyWith(requestError, "This order can no longer be cancelled."));
          } else {
            setError(errorCopy(requestError, "Unable to cancel order."));
          }
        })
        .finally(() => {
          setCancelingOrderId(null);
        });
    },
    [load, onOrderChanged],
  );

  return { orders, loaded, loading, error, cancelingOrderId, load, reload, cancel };
}

export type OrdersState = ReturnType<typeof useOrders>;
