import { isJsonObject } from "./decode";

export interface ApiErrorDetails {
  status?: number | undefined;
  /** The backend's machine-readable error code, e.g. CART_RESTAURANT_CONFLICT. */
  code?: string | undefined;
  traceId?: string | undefined;
  /** The response's Retry-After in seconds (see parseRetryAfter), null without one. */
  retryAfter?: number | null | undefined;
  body?: string | undefined;
  cause?: unknown;
}

export class ApiError extends Error {
  readonly status: number | undefined;
  readonly code: string | undefined;
  readonly traceId: string | undefined;
  /**
   * Seconds the server asked the client to wait before retrying (the Retry-After
   * header the rate limiter sends with every 429), null when it sent none.
   */
  readonly retryAfter: number | null;
  readonly body: string | undefined;

  constructor(
    message: string,
    { status, code, traceId, retryAfter = null, body, cause }: ApiErrorDetails = {},
  ) {
    super(message, cause === undefined ? undefined : { cause });
    this.name = "ApiError";
    this.status = status;
    this.code = code;
    this.traceId = traceId;
    this.retryAfter = retryAfter;
    this.body = body;
  }
}

/**
 * The delay-seconds form of a Retry-After header ("3"), or null. The HTTP-date form,
 * a negative or fractional number and anything else are ignored: the backend sends
 * whole seconds.
 */
export const parseRetryAfter = (value: string | null): number | null => {
  const trimmed = value?.trim() ?? "";
  if (!/^\d+$/.test(trimmed)) {
    return null;
  }
  const seconds = Number(trimmed);
  return Number.isSafeInteger(seconds) ? seconds : null;
};

/** True when `error` is an ApiError the backend tagged with `code`. */
export const hasErrorCode = (error: unknown, code: string): boolean =>
  error instanceof ApiError && error.code === code;

const statusMessages: Readonly<Record<number, string>> = {
  400: "The request is invalid. Check the fields and try again.",
  401: "Sign in to continue.",
  403: "This account is not allowed to perform that action.",
  404: "The requested record was not found.",
  409: "The server rejected this state change. Refresh and try again.",
  429: "Too many requests. Wait a moment and try again.",
  500: "The server failed to complete the request.",
  502: "The server is unavailable right now. Try again in a moment.",
  503: "The server is unavailable right now. Try again in a moment.",
  504: "The server took too long to answer. Try again in a moment.",
};

const parseJson = (text: string): unknown => {
  try {
    const parsed: unknown = JSON.parse(text);
    return parsed;
  } catch {
    return null;
  }
};

const stringField = (body: unknown, key: string): string | undefined => {
  if (!isJsonObject(body)) {
    return undefined;
  }
  const value = body[key];
  return typeof value === "string" && value !== "" ? value : undefined;
};

type UnauthorizedListener = (error: ApiError) => void;

const unauthorizedListeners = new Set<UnauthorizedListener>();

/**
 * Registers a callback for 401 responses from endpoints that need a signed-in
 * session. Returns the unsubscribe function, so it can be returned from an effect.
 */
export const onUnauthorized = (listener: UnauthorizedListener): (() => void) => {
  unauthorizedListeners.add(listener);
  return () => {
    unauthorizedListeners.delete(listener);
  };
};

const notifyUnauthorized = (error: ApiError) => {
  unauthorizedListeners.forEach((listener) => listener(error));
};

// Not `instanceof Error`: fetch rejects with a DOMException, which need not share the
// realm of the page's Error (it does not under jsdom).
export const isAbortError = (error: unknown): boolean =>
  typeof error === "object" && error !== null && "name" in error && error.name === "AbortError";

export const createIdempotencyKey = (): string => {
  const cryptoApi = typeof window !== "undefined" ? window.crypto : undefined;

  if (typeof cryptoApi?.randomUUID === "function") {
    return cryptoApi.randomUUID();
  }

  return `req-${Date.now()}-${Math.random().toString(16).slice(2)}`;
};

export interface RequestOptions {
  method?: "GET" | "POST" | "PUT" | "PATCH" | "DELETE";
  headers?: Record<string, string>;
  body?: string;
  signal?: AbortSignal | undefined;
  fallbackMessage?: string;
  reportUnauthorized?: boolean;
}

/** Longer than any write takes: one still unanswered by then ends like an unreachable server. */
const REQUEST_TIMEOUT_MS = 60_000;

/**
 * fetch wrapper for the backend JSON API.
 *
 * - Sends the session cookie and forwards `signal`, so callers can abort stale requests.
 *   A request without one (every write) gives up after REQUEST_TIMEOUT_MS.
 * - Throws ApiError for non-2xx responses, carrying the status, error code, X-Trace-Id
 *   and Retry-After, and without a status when the answer never arrived whole.
 * - A 401 from an endpoint that requires a session tells every onUnauthorized listener
 *   that the session is gone. `/login` and `/me` opt out with reportUnauthorized: false
 *   because a 401 there means bad credentials or a guest visitor.
 * - Resolves with the parsed JSON body as `unknown` (null for an empty or non-JSON
 *   body); the endpoint functions decode it into typed DTOs.
 */
export const request = async (
  url: string,
  {
    method = "GET",
    headers,
    body,
    signal,
    fallbackMessage = "Request failed",
    reportUnauthorized = true,
  }: RequestOptions = {},
): Promise<unknown> => {
  let response: Response;
  let text: string;

  try {
    response = await fetch(url, {
      method,
      credentials: "include",
      headers,
      body,
      signal: signal ?? AbortSignal.timeout(REQUEST_TIMEOUT_MS),
    });
    text = await response.text();
  } catch (error) {
    // Only the caller's own abort: some browsers report the timeout as an AbortError too.
    if (signal?.aborted) {
      throw error;
    }
    throw new ApiError("Unable to reach the server. Check the connection and try again.", {
      cause: error,
    });
  }

  if (response.status < 200 || response.status >= 300) {
    const parsed = text ? parseJson(text) : null;
    // Only the backend's JSON error names a message. Any other body (a proxy's HTML error
    // page) stays in `body` for support and is never shown.
    const message =
      stringField(parsed, "message") ??
      stringField(parsed, "error") ??
      statusMessages[response.status] ??
      fallbackMessage;
    const error = new ApiError(message, {
      status: response.status,
      code: stringField(parsed, "code"),
      traceId: response.headers.get("X-Trace-Id") || stringField(parsed, "trace_id"),
      retryAfter: parseRetryAfter(response.headers.get("Retry-After")),
      body: text,
    });

    if (response.status === 401 && reportUnauthorized) {
      notifyUnauthorized(error);
    }
    throw error;
  }

  const contentType = response.headers.get("content-type");

  if (contentType && contentType.includes("application/json")) {
    const json: unknown = JSON.parse(text);
    return json;
  }

  return null;
};
