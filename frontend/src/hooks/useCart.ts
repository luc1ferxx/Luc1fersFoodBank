import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { createIdempotencyKey, hasErrorCode } from "../api/client";
import { type Cart, type CartItem, type CurrentUser, ERROR_CODES, type MenuItem } from "../api/dto";
import {
  addItemToCart,
  clearCart,
  getCart,
  removeCartItem,
  updateCartItem,
} from "../api/endpoints";
import { EMPTY_CART, buildCartItemMap, countCartItems, errorCopy } from "../lib/format";
import { withEntry, withoutEntry } from "../lib/maps";
import { useLatestRequest } from "./useLatestRequest";

/** The confirmation belongs to the snapshot that caused the restaurant conflict. */
export interface CartConflict {
  item: MenuItem;
  snapshot: Cart;
}

interface MenuItemError {
  message: string;
  name: string;
  seq: number;
}

export interface MenuItemErrorNotice {
  menuItemId: number;
  name: string;
  message: string;
}

const NO_MENU_ITEM_ERRORS: ReadonlyMap<number, MenuItemError> = new Map();

const sameSnapshot = (a: Cart | null, b: Cart) =>
  a?.cart_id === b.cart_id && a.cart_version === b.cart_version;

/**
 * Writes echo exactly the cart the customer saw. A successful add or edit answers with the
 * changed cart, which takes that snapshot's place. CART_CHANGED, a checkout or Clear cart
 * invalidates it: until a primary read succeeds, no new command can use it.
 * An ordinary network failure keeps the attempted add's key for a retry from the same view.
 * One command runs at a time (`busy`): a second one would echo the version the first is
 * changing, and the backend would refuse it with CART_CHANGED once the first commits.
 */
export function useCart(user: CurrentUser | null, requireSession: (message: string) => void) {
  const [cart, setCart] = useState<Cart>(EMPTY_CART);
  const [error, setError] = useState("");
  const [recovery, setRecovery] = useState<"loading" | "failed" | "account" | null>(null);
  // A workspace switch or an older edit can start another read before React renders.
  const needsPrimary = useRef(false);
  const lastSnapshot = useRef<Cart | null>(null);
  const addKeys = useRef(new Map<string, string>());
  const [menuItemErrorEntries, setMenuItemErrorEntries] = useState(NO_MENU_ITEM_ERRORS);
  const lastMenuItemErrorSeq = useRef(0);
  const [pendingMenuItemId, setPendingMenuItemId] = useState<number | null>(null);
  const [pendingCartItemId, setPendingCartItemId] = useState<number | null>(null);
  const [clearing, setClearing] = useState(false);
  const [conflict, setConflict] = useState<CartConflict | null>(null);
  const [conflictPending, setConflictPending] = useState(false);
  const [conflictError, setConflictError] = useState("");
  // A ref, not `busy`: a second click can run a callback from a render before the first command.
  const commandRunning = useRef(false);
  const busy =
    pendingMenuItemId !== null || pendingCartItemId !== null || clearing || conflictPending;
  const nextCartSignal = useLatestRequest();

  const setMenuItemError = useCallback((menuItemId: number, name: string, message: string) => {
    if (!message) {
      setMenuItemErrorEntries((current) => withoutEntry(current, menuItemId));
      return;
    }
    lastMenuItemErrorSeq.current += 1;
    const entry = { message, name, seq: lastMenuItemErrorSeq.current };
    setMenuItemErrorEntries((current) => withEntry(current, menuItemId, entry));
  }, []);

  const menuItemErrors = useMemo<ReadonlyMap<number, string>>(
    () => new Map([...menuItemErrorEntries].map(([id, entry]) => [id, entry.message])),
    [menuItemErrorEntries],
  );

  const menuItemErrorList = useMemo<readonly MenuItemErrorNotice[]>(
    () =>
      [...menuItemErrorEntries]
        .sort(([, a], [, b]) => a.seq - b.seq)
        .map(([menuItemId, { name, message }]) => ({ menuItemId, name, message })),
    [menuItemErrorEntries],
  );

  const show = useCallback((data: Cart, errorsBefore: number, notice = "") => {
    const previous = lastSnapshot.current;
    if (previous && previous.cart_id !== data.cart_id) {
      // Another tab changed the session cookie. Do not adopt that account's cart or
      // authorize a payment with the form the previous account filled in.
      needsPrimary.current = true;
      setCart(EMPTY_CART);
      setConflict(null);
      setRecovery("account");
      setError("Your shopping session changed. Reload the page to continue.");
      return;
    }
    if (!sameSnapshot(previous, data)) {
      addKeys.current.clear();
      setConflict(null);
      setConflictError("");
    }
    lastSnapshot.current = data;
    needsPrimary.current = false;
    setRecovery(null);
    setCart(data);
    setError(notice);
    // A card refused during the read keeps its message.
    setMenuItemErrorEntries((current) => {
      const kept = [...current].filter(([, entry]) => entry.seq > errorsBefore);
      return kept.length === current.size ? current : new Map(kept);
    });
  }, []);

  const load = useCallback(
    (notice = "", card?: Pick<MenuItem, "id" | "name">) => {
      const signal = nextCartSignal();
      const errorsBefore = lastMenuItemErrorSeq.current;
      const latest = needsPrimary.current;
      return getCart({ signal, latest })
        .then((data) => {
          if (!signal.aborted) show(data, errorsBefore, notice);
        })
        .catch((requestError: unknown) => {
          if (signal.aborted) return;
          if (latest || !lastSnapshot.current) {
            needsPrimary.current = true;
            setRecovery("failed");
            setCart(EMPTY_CART);
            setConflict(null);
          }
          const message = errorCopy(requestError, "Unable to load the latest cart.");
          setError(message);
          if (card) setMenuItemError(card.id, card.name, message);
        });
    },
    [nextCartSignal, setMenuItemError, show],
  );

  const refresh = useCallback(() => load(), [load]);

  const invalidate = useCallback(
    (notice = "", card?: Pick<MenuItem, "id" | "name">) => {
      // A replay can return the old order after another device has already started a new cart.
      // Discard pending replacement confirmations. Only the current primary snapshot is actionable.
      needsPrimary.current = true;
      setRecovery("loading");
      setError("");
      setConflict(null);
      setConflictError("");
      return load(notice, card);
    },
    [load],
  );

  const refreshLatest = useCallback(() => invalidate(), [invalidate]);

  useEffect(() => {
    if (user) void refresh();
  }, [user, refresh]);

  const itemsByMenuId = useMemo(() => buildCartItemMap(cart), [cart]);
  const itemCount = useMemo(() => countCartItems(cart), [cart]);
  const cartRestaurantId = cart.order_items[0]?.restaurant_id ?? null;

  const actionable = useCallback(
    (snapshot: Cart) => !needsPrimary.current && sameSnapshot(lastSnapshot.current, snapshot),
    [],
  );

  /** Runs `command` unless another one is running; then it does nothing. */
  const exclusive = useCallback(async (command: () => Promise<void>) => {
    if (commandRunning.current) return;
    commandRunning.current = true;
    try {
      await command();
    } finally {
      commandRunning.current = false;
    }
  }, []);

  const applyWrite = useCallback(
    (snapshot: Cart, changed: Cart | null, card?: Pick<MenuItem, "id" | "name">) => {
      // Clear cart returns no cart, and a late answer is older than what is shown or being read.
      if (!changed || !actionable(snapshot)) return invalidate("", card);
      nextCartSignal(); // A read that started before this write must not replace its cart.
      show(changed, lastMenuItemErrorSeq.current);
      return Promise.resolve();
    },
    [actionable, invalidate, nextCartSignal, show],
  );

  // An add increments a quantity. Retry it with one key per item, snapshot and action, even
  // after a lost response. A restaurant switch is a distinct, explicitly confirmed action.
  const add = useCallback(
    async (item: MenuItem, snapshot: Cart, replace: boolean) => {
      const slot = JSON.stringify([snapshot.cart_id, snapshot.cart_version, item.id, replace]);
      const key = addKeys.current.get(slot) ?? createIdempotencyKey();
      addKeys.current.set(slot, key);
      setMenuItemError(item.id, item.name, "");
      let changed: Cart;
      try {
        changed = await addItemToCart(item.id, snapshot, key, replace);
      } catch (requestError) {
        if (!actionable(snapshot)) return;
        if (hasErrorCode(requestError, ERROR_CODES.cartChanged)) {
          await invalidate(errorCopy(requestError, "Review the changed cart before trying again."));
        } else if (!replace && hasErrorCode(requestError, ERROR_CODES.cartRestaurantConflict)) {
          setConflict({ item, snapshot });
        } else if (replace) {
          setConflictError(errorCopy(requestError, "Unable to switch restaurants."));
        } else {
          setMenuItemError(item.id, item.name, errorCopy(requestError, "Unable to add item."));
        }
        return;
      }
      await applyWrite(snapshot, changed, item);
    },
    [actionable, applyWrite, invalidate, setMenuItemError],
  );

  const addItem = useCallback(
    async (item: MenuItem) => {
      if (!user) {
        requireSession("Sign in to add menu items to your cart.");
        return;
      }
      if (conflict || !actionable(cart)) return;
      await exclusive(async () => {
        setPendingMenuItemId(item.id);
        try {
          await add(item, cart, false);
        } finally {
          setPendingMenuItemId(null);
        }
      });
    },
    [actionable, add, cart, conflict, exclusive, requireSession, user],
  );

  const dismissConflict = useCallback(() => {
    if (!conflictPending) {
      setConflict(null);
      setConflictError("");
    }
  }, [conflictPending]);

  const resolveConflict = useCallback(async () => {
    if (!conflict || !actionable(conflict.snapshot)) return;
    await exclusive(async () => {
      setConflictPending(true);
      setConflictError("");
      try {
        await add(conflict.item, conflict.snapshot, true);
      } finally {
        setConflictPending(false);
      }
    });
  }, [actionable, add, conflict, exclusive]);

  const edit = useCallback(
    async (
      change: () => Promise<Cart | null>,
      report: (message: string) => void,
      card?: Pick<MenuItem, "id" | "name">,
    ) => {
      if (!actionable(cart)) return;
      let changed: Cart | null;
      try {
        changed = await change();
      } catch (requestError) {
        if (!actionable(cart)) return;
        const message = errorCopy(requestError, "Unable to update the cart.");
        if (hasErrorCode(requestError, ERROR_CODES.cartChanged)) {
          await invalidate(message);
        } else {
          report(message);
        }
        return;
      }
      await applyWrite(cart, changed, card);
    },
    [actionable, applyWrite, cart, invalidate],
  );

  const decreaseItem = useCallback(
    (menuItemId: number) => {
      const item = cart.order_items.find((line) => line.menu_item_id === menuItemId);
      if (!item) return Promise.resolve();
      const report = (message: string) =>
        setMenuItemError(menuItemId, item.menu_item_name, message);
      return exclusive(() => {
        setPendingMenuItemId(menuItemId);
        report("");
        return edit(
          () => updateCartItem(item.order_item_id, Math.max(item.quantity - 1, 0), cart),
          report,
          { id: menuItemId, name: item.menu_item_name },
        ).finally(() => setPendingMenuItemId(null));
      });
    },
    [cart, edit, exclusive, setMenuItemError],
  );

  const setLineQuantity = useCallback(
    (item: CartItem, nextQuantity: number) =>
      exclusive(() => {
        setPendingCartItemId(item.order_item_id);
        return edit(
          () =>
            nextQuantity <= 0
              ? removeCartItem(item.order_item_id, cart)
              : updateCartItem(item.order_item_id, nextQuantity, cart),
          setError,
        ).finally(() => setPendingCartItemId(null));
      }),
    [cart, edit, exclusive],
  );

  const removeAll = useCallback(
    () =>
      exclusive(() => {
        setClearing(true);
        return edit(() => clearCart(cart).then(() => null), setError).finally(() =>
          setClearing(false),
        );
      }),
    [cart, edit, exclusive],
  );

  return {
    cart,
    error,
    recovery,
    menuItemErrors,
    menuItemErrorList,
    itemCount,
    itemsByMenuId,
    cartRestaurantId,
    pendingMenuItemId,
    pendingCartItemId,
    clearing,
    busy,
    conflict,
    conflictPending,
    conflictError,
    addItem,
    decreaseItem,
    setLineQuantity,
    removeAll,
    resolveConflict,
    dismissConflict,
    refreshLatest,
    refresh,
  };
}

export type CartState = ReturnType<typeof useCart>;
