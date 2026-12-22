import { useCallback, useEffect, useRef, useState } from "react";
import { ApiError, createIdempotencyKey, isAbortError } from "../api/client";
import type { CurrentUser, Order, OrderStatus } from "../api/dto";
import { cancelOrder, getOrders } from "../api/endpoints";
import { errorCopy, errorCopyWith } from "../lib/format";
import { withEntry, withoutEntry } from "../lib/maps";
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
  // Why an order's cancel failed, by order id, until that order's next cancel (cancelErrorOf).
  const [cancelErrors, setCancelErrors] = useState<
    ReadonlyMap<number, { message: string; refused: boolean }>
  >(new Map());
  const [canceling, setCanceling] = useState<ReadonlySet<number>>(new Set());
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
      setCanceling((current) => new Set(current).add(order.id));
      setCancelErrors((current) => withoutEntry(current, order.id));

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
          const refused = requestError instanceof ApiError && requestError.status === 409;
          if (refused) {
            // The order moved on meanwhile (the restaurant started it): read it as it is now.
            await load();
          }
          setCancelErrors((current) =>
            withEntry(current, order.id, {
              message: refused
                ? errorCopyWith(requestError, "This order can no longer be cancelled.")
                : errorCopy(requestError, "Unable to cancel order."),
              refused,
            }),
          );
        })
        .finally(() => {
          setCanceling((current) => new Set([...current].filter((id) => id !== order.id)));
        });
    },
    [load, onOrderChanged],
  );

  /**
   * Why the order's last cancel failed. A refusal (409) stays true, so it stays; another failure
   * shows only while the order can still be cancelled, since a read may show that the cancel went
   * through after all (its answer was lost) or that the restaurant took the order meanwhile.
   */
  const cancelErrorOf = useCallback(
    (order: Order) => {
      const failure = cancelErrors.get(order.id);
      return failure && (failure.refused || CANCELLABLE_STATUSES.has(order.status))
        ? failure.message
        : "";
    },
    [cancelErrors],
  );

  return { orders, loaded, loading, error, cancelErrorOf, canceling, load, reload, cancel };
}

export type OrdersState = ReturnType<typeof useOrders>;
