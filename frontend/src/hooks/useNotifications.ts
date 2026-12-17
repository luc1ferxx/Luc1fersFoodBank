import { useCallback, useEffect, useRef, useState } from "react";
import { isAbortError } from "../api/client";
import type { CurrentUser, OrderNotification } from "../api/dto";
import { getNotifications } from "../api/endpoints";
import { errorCopy } from "../lib/format";
import { useLatestRequest } from "./useLatestRequest";
import { usePolling } from "./usePolling";

export const NOTIFICATION_POLL_MS = 15000;
/** How many of the newest notifications a read asks for. */
export const NOTIFICATION_LIMIT = 50;

/**
 * Order notifications for the signed-in user, read again on a `notifications` signal
 * while the user's stream is open, at most once a second (`usePolling` folds a burst
 * into one read, and reads every 60 seconds then, in case a signal was lost), else
 * polled every 15 seconds, while polling is enabled. Polling stops while
 * the tab is hidden and catches up with one immediate request when the tab becomes
 * visible again. It also stops while the ordering page is not the shown workspace
 * (`shown: false`).
 *
 * `onNewNotifications` is called when a read (on a signal, a poll, `load()` or
 * `reload()`) brings notifications the previous read did not: the backend wrote them
 * since (an order completed, say), and the page reads the data it is about again. A new
 * one can have a lower id than one read before, since two consumers can commit in the
 * other order than they took their ids. It gets those new notifications, and whether
 * the read may have missed some: a full page of only new ones can hide older new ones
 * beyond it. The first read only sets that baseline, and a superseded or failed read
 * changes nothing. That is how the order list and the after-sales overview follow the
 * `notifications` signal: every change they show also writes a notification (ADR 0003),
 * so they need no topic.
 */
export function useNotifications(
  user: CurrentUser | null,
  {
    shown = true,
    onNewNotifications,
  }: {
    shown?: boolean;
    onNewNotifications?: (fresh: OrderNotification[], mayHaveMissed: boolean) => void;
  } = {},
) {
  const [notifications, setNotifications] = useState<OrderNotification[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState("");
  const [polling, setPolling] = useState(true);
  const nextNotificationsSignal = useLatestRequest();
  // The ids the latest read brought; null until the first read answers.
  const seenIdsRef = useRef<ReadonlySet<number> | null>(null);
  // The latest callback, so a new one does not change `load` (and read again).
  const onNewNotificationsRef = useRef(onNewNotifications);
  useEffect(() => {
    onNewNotificationsRef.current = onNewNotifications;
  }, [onNewNotifications]);

  const load = useCallback(() => {
    const signal = nextNotificationsSignal();
    return getNotifications({ limit: NOTIFICATION_LIMIT, signal })
      .then((data) => {
        if (!signal.aborted) {
          setNotifications(data);
          setError("");
          const seen = seenIdsRef.current;
          seenIdsRef.current = new Set(data.map((notification) => notification.id));
          const fresh =
            seen === null ? [] : data.filter((notification) => !seen.has(notification.id));
          if (fresh.length > 0) {
            onNewNotificationsRef.current?.(fresh, fresh.length >= NOTIFICATION_LIMIT);
          }
        }
      })
      .catch((requestError: unknown) => {
        if (!signal.aborted && !isAbortError(requestError)) {
          setError(errorCopy(requestError, "Unable to load notifications."));
        }
      });
  }, [nextNotificationsSignal]);

  useEffect(() => {
    if (user) {
      void load();
    }
  }, [user, load]);

  const reload = useCallback(() => {
    setLoading(true);
    return load().finally(() => setLoading(false));
  }, [load]);

  usePolling(() => void load(), {
    enabled: Boolean(user) && polling && shown,
    intervalMs: NOTIFICATION_POLL_MS,
    signalTopic: "notifications",
  });

  return { notifications, loading, error, polling, setPolling, load, reload };
}

export type NotificationsState = ReturnType<typeof useNotifications>;
