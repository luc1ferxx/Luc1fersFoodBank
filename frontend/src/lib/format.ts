import { ApiError } from "../api/client";
import { type CurrencyCode, LEGACY_CURRENCY } from "../api/currency";
import { type Cart, ERROR_CODES } from "../api/dto";

export const EMPTY_CART: Cart = Object.freeze({
  cart_id: "",
  cart_version: 0,
  order_items: [],
  total_price: 0,
  currency: LEGACY_CURRENCY,
});

/** Money is written the way the (English) UI copy is: $12.50, €0.50, ¥950. */
const MONEY_LOCALE = "en-US";

const moneyFormats = new Map<CurrencyCode, Intl.NumberFormat>();

const moneyFormat = (currency: CurrencyCode): Intl.NumberFormat => {
  let format = moneyFormats.get(currency);
  if (!format) {
    format = new Intl.NumberFormat(MONEY_LOCALE, { style: "currency", currency });
    moneyFormats.set(currency, format);
  }
  return format;
};

/**
 * `amount` in `currency`, with the currency's symbol and its own number of decimals
 * (two for USD and EUR, none for JPY). The one place the UI formats money.
 */
export const formatMoney = (amount: number, currency: CurrencyCode): string =>
  moneyFormat(currency).format(amount);

/**
 * The decimals of an amount in `currency`, as ISO 4217 has them and the backend's `Money`
 * checks them: two for USD and EUR, none for JPY and KRW.
 */
export const minorDigits = (currency: CurrencyCode): number =>
  // A currency format always resolves its decimals; the lib types them as optional.
  moneyFormat(currency).resolvedOptions().maximumFractionDigits ?? 2;

/**
 * `price` times `quantity`, computed in integer hundredths: amounts have two decimals,
 * and 0.1 * 3 is 0.30000000000000004 in floating point.
 */
export const lineTotal = (price: number, quantity: number): number =>
  (Math.round(price * 100) * quantity) / 100;

/** A date and time without an offset, as Java writes a LocalDateTime: 2026-10-20T12:00, ...:00, ...:00.123456. */
const LOCAL_DATE_TIME = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?$/;

/**
 * A backend timestamp with its zone made explicit. The backend runs in UTC and writes every
 * timestamp as a LocalDateTime, without an offset ("2026-10-20T12:00:00"), which a browser
 * would read in its own zone; such a string gets a "Z". One that already carries "Z" or an
 * offset, and anything that is not a date and time, is returned as it is.
 */
export const utcTimestamp = (value: string): string =>
  LOCAL_DATE_TIME.test(value) ? `${value}Z` : value;

/**
 * Milliseconds since the epoch of a backend timestamp, read as UTC when it has no offset
 * (see `utcTimestamp`); NaN when it does not parse. The one way the UI reads a backend time.
 */
export const parseTimestamp = (value: string): number => Date.parse(utcTimestamp(value));

/** A backend timestamp in the browser's zone and locale. */
export const formatDateTime = (value: string | null | undefined): string => {
  if (!value) {
    return "Pending timestamp";
  }

  const time = parseTimestamp(value);

  if (Number.isNaN(time)) {
    return value;
  }

  return new Date(time).toLocaleString();
};

/**
 * The time left until `deadline` (a backend timestamp, see `parseTimestamp`) at `now`:
 * "1d 4h", "3h 12m", "2m 05s", "40s"; null once it passed or when it does not parse.
 */
export const timeLeft = (deadline: string, now: number): string | null => {
  const left = parseTimestamp(deadline) - now;
  if (Number.isNaN(left) || left <= 0) {
    return null;
  }
  const seconds = Math.floor(left / 1000);
  const days = Math.floor(seconds / 86400);
  const hours = Math.floor((seconds % 86400) / 3600);
  const minutes = Math.floor((seconds % 3600) / 60);
  if (days > 0) {
    return `${days}d ${hours}h`;
  }
  if (hours > 0) {
    return `${hours}h ${minutes}m`;
  }
  if (minutes > 0) {
    return `${minutes}m ${String(seconds % 60).padStart(2, "0")}s`;
  }
  return `${seconds}s`;
};

export const formatCardNumberInput = (value = ""): string =>
  value
    .replace(/\D/g, "")
    .slice(0, 16)
    .replace(/(\d{4})(?=\d)/g, "$1 ");

export const formatExpiryInput = (value = ""): string => {
  const digits = value.replace(/\D/g, "").slice(0, 4);

  if (digits.length <= 2) {
    return digits;
  }

  return `${digits.slice(0, 2)}/${digits.slice(2)}`;
};

export const formatSecurityCode = (value = ""): string => value.replace(/\D/g, "").slice(0, 4);

export const countCartItems = (cart: Cart): number =>
  cart.order_items.reduce((sum, item) => sum + item.quantity, 0);

export interface CartLineRef {
  orderItemId: number;
  quantity: number;
}

/** Cart lines keyed by menu item id, for the menu cards' quantity steppers. */
export const buildCartItemMap = (cart: Cart): ReadonlyMap<number, CartLineRef> =>
  new Map(
    cart.order_items.map((item) => [
      item.menu_item_id,
      { orderItemId: item.order_item_id, quantity: item.quantity },
    ]),
  );

/**
 * What a refused (429 RATE_LIMITED) request tells the user: when to try again, from
 * the response's Retry-After seconds, or to wait a moment when it had none.
 */
const rateLimitedMessage = (retryAfter: number | null): string =>
  retryAfter === null
    ? "Too many requests. Wait a moment and try again."
    : `Too many requests. Try again in ${retryAfter} ${retryAfter === 1 ? "second" : "seconds"}.`;

const isRateLimited = (error: ApiError): boolean =>
  error.status === 429 || error.code === ERROR_CODES.rateLimited;

/**
 * User-facing copy for a failed request: "<status>: <message> Trace <id>." for API
 * errors, the message for other errors, `fallback` when there is nothing better. A
 * rate-limited request's message is rateLimitedMessage, not the backend's.
 */
export const errorCopy = (error: unknown, fallback: string): string => {
  if (error instanceof ApiError) {
    const prefix = error.status ? `${error.status}: ` : "";
    const message = isRateLimited(error)
      ? rateLimitedMessage(error.retryAfter)
      : error.status === 503 && error.code === ERROR_CODES.stockBusy
        ? "This item is in high demand. Wait a moment and try checkout again."
        : error.message || fallback;
    const trace = error.traceId ? ` Trace ${error.traceId}.` : "";
    return `${prefix}${message}${trace}`;
  }

  if (error instanceof Error && error.message) {
    return error.message;
  }

  return fallback;
};

/**
 * errorCopy with the UI's own `message` in place of the server's, for a failure the server's
 * words do not explain to the user. Only the message changes: the status and the trace id stay.
 */
export const errorCopyWith = (error: unknown, message: string): string =>
  errorCopy(
    error instanceof ApiError
      ? new ApiError(message, {
          status: error.status,
          code: error.code,
          traceId: error.traceId,
          retryAfter: error.retryAfter,
        })
      : null,
    message,
  );
