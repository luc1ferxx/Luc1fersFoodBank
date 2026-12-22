# Core API Map

## Customer APIs

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/signup` | Create a customer account, body `email`, `password`, `first_name`, `last_name`; a password over 72 bytes in UTF-8 (the most BCrypt takes; a character outside ASCII takes 2 to 4) is `400 BAD_REQUEST` "Password must be at most 72 bytes", and a first or last name over 100 characters or with a control character (U+0000 to U+001F, U+007F) is `400 VALIDATION_FAILED` |
| `POST` | `/login` | Start a server-side session |
| `POST` | `/logout` | End the session |
| `GET` | `/me` | Read current session user: `roles`, plus the bound `merchant` / `rider` (or `null`) for staff logins |
| `GET` | `/restaurants` | List restaurant summaries in ID order. The ordering page reads `id`, `name`, `address`, `phone`, `image_url` and `currency` here and fetches only the selected menu. Menu edits leave this list's ETag unchanged. [Public HTTP caching](correctness.md#catalog-caching) |
| `GET` | `/restaurant/{restaurantId}/menu` | List one restaurant's menu items. An unknown restaurant gets `404`. Publicly cacheable with an ETag. |
| `GET` | `/restaurants/menu` | List restaurants with their menus for clients that need the full catalog. Publicly cacheable with an ETag. |
| `GET` | `/cart` | Read the cart, with `cart_id` (decimal string) and `cart_version`. Use `?latest=true` to refresh from the primary after checkout or a conflict. |
| `POST` | `/cart` | Add one item and return the changed cart. With snapshot fields, send an `Idempotency-Key`. Set `replace_cart: true` only to confirm an atomic restaurant switch. |
| `PUT` | `/cart/items/{orderItemId}` | Update quantity and return the changed cart, passing both snapshot fields in the JSON body |
| `DELETE` | `/cart/items/{orderItemId}` | Remove item and return the changed cart, passing both snapshot fields in the query |
| `DELETE` | `/cart` | Empty the cart (`204`). Pass both snapshot fields in the query. |
| `POST` | `/payments/checkout` | Simulated payment with an idempotency key. Send both snapshot fields from the displayed cart. A stale confirmation gets `409 CART_CHANGED`, a shortage gets `409 OUT_OF_STOCK`. See [cart confirmation](cart-confirmation.md) and [stock](correctness.md#stock). |
| `GET` | `/orders` | List current user's orders, newest first (`?limit=` 1 to 100, 50 by default, no next page); each carries `id` (the key the order paths take) and `order_no` (the public order number, a JSON string) |
| `POST` | `/orders/{orderId}/cancel` | Cancel an eligible order. After pickup, a customer's [automatic refund](after-sales.md#automatic-refund-of-a-cancelled-paid-order) is a share of the payment (50% by default). |
| `GET` | `/orders/{orderId}/history` | The order's status changes, oldest first (owner or admin; `404` for anyone else) |
| `GET` | `/notifications` | List order notifications, newest first (`?limit=` 1 to 100, 50 by default, no next page) |
| `GET` | `/events/stream` | Server-Sent Events: change signals for the login's lists (see [Push Signals](push-signals.md#push-signals-sse)) |
| `GET`, `POST` | `/after-sales/cases/**`, `/orders/{orderId}/after-sales` | Refund requests and the answers to them (see [After-Sales Refunds](after-sales.md#after-sales-refunds)) |

Both checkout routes can return `503 STOCK_BUSY` with `Retry-After: 1` when optional hot-item admission is
full. Keep the same cart confirmation, request body and idempotency key when retrying. A `409 OUT_OF_STOCK`
means the item is short and the cart needs review. See [stock](correctness.md#stock).

Cart snapshot fields are `expected_cart_id` (echo the exact string, e.g. `"42"`) and `expected_cart_version`
(integer from 0 to 9007199254740991). Send the pair with every edit. Both checkout endpoints accept the same
pair. After a lost response, repeat the same body and key. After `409 CART_CHANGED`, read the primary and
ask the customer to confirm again. Old requests without either field and version-only checkouts remain supported.
See [cart confirmation](cart-confirmation.md) for retries and preconditions.

## Merchant orders

`GET /merchant/orders/page?status=PAID&limit=50` returns `orders`, the full `waiting_count` for that restaurant
and an optional `next_cursor`. Pass that value as `cursor` with the same filter. Invalid or mismatched cursors
return 400. The PAID queue serves the earliest `accept_by` first, then undated orders by receipt time.
The array endpoint `GET /merchant/orders` remains available. See [fulfilment](fulfilment.md).

## Admin and Recovery APIs

The optional body of `POST /cart/checkout` accepts `{"expected_cart_id":"42","expected_cart_version":7}`.

| Method | Path | Purpose |
| --- | --- | --- |
| `POST` | `/cart/checkout` | Check out the admin's own cart as an unpaid `PLACED` order (for example a phone order, marked paid later with `PATCH /orders/{orderId}/status`), with idempotency key; it takes stock like a paid checkout, with the same `409 OUT_OF_STOCK`; `403` without `ROLE_ADMIN`; not audited: the order is the admin's own, and its status history records the admin's login as the customer who placed it |
| `PATCH` | `/orders/{orderId}/status` | Move order through the status state machine |
| `GET` | `/admin/outbox/events/failed?limit=50` | Inspect failed outbox events |
| `POST` | `/admin/outbox/events/{eventId}/retry` | Reset failed outbox event to `PENDING` |
| `POST` | `/admin/outbox/events/{eventId}/abandon` | Give up on a failed event that can never be published (`{"reason": ...}`, audited), releasing the later events of its aggregate |
| `PATCH` | `/admin/menu-items/{menuItemId}` | Update a menu item's `name`, `description` or `price` (0 to 99,999,999.99, at most two decimal places; `400 VALIDATION_FAILED` otherwise); evicts that restaurant's cached menu after commit |
| `PATCH` | `/admin/restaurants/{restaurantId}` | Update a restaurant's `name`, `address`, `phone` or `image_url`; evicts the cached restaurant list after commit |
| `GET` | `/admin/menu-items/{menuItemId}/stock` | A menu item's stock limit, `{"menu_item_id": 5, "remaining": 7}`, without `remaining` when the item is unlimited (see [Stock](correctness.md#stock)); `404` for an unknown item |
| `PUT` | `/admin/menu-items/{menuItemId}/stock` | Set the limit, body `{"remaining": 10}` with a whole number from 0 to 1,000,000: a missing, `null`, non-numeric, fractional (`10.9`, `-0.5`, also `10.0`) or out-of-range `remaining` is `400`, while a numeric string is still read as its number; answers like `GET`; `404` for an unknown item; audited when the limit changed |
| `DELETE` | `/admin/menu-items/{menuItemId}/stock` | Remove the limit (the item is unlimited again); answers `{"menu_item_id": 5}`; `404` for an unknown item; audited when the item had a limit |
| `POST` | `/dead-letters/{deadLetterEventId}/replay` | Replay a stored dead-letter event |
| `GET`, `POST` | `/admin/merchants`, `/admin/riders` | List or provision merchant and rider logins (see [Provisioning merchants and riders](fulfilment.md#provisioning-merchants-and-riders)) |
| `PATCH` | `/admin/merchants/{merchantId}`, `/admin/riders/{riderId}` | Activate or deactivate a merchant or rider, body `{"active": false}` |
| `GET`, `POST` | `/admin/after-sales/**`, `/admin/refunds/**` | After-sales queue and arbitration, refunds and the retry of a failed one (see [After-Sales Refunds](after-sales.md#after-sales-refunds)) |
| `GET` | `/admin/audit-log?limit=50&before_id=` | Audit log of the admin actions above but the unpaid checkout, of the riders' own changes and of ignored dead-letter failures (see [Order State](correctness.md#order-state)), newest first; pass the last entry's `id` as `before_id` for the next page |

## Operational APIs

| Method | Path | Purpose |
| --- | --- | --- |
| `GET` | `/actuator/health` | Aggregate health |
| `GET` | `/actuator/health/liveness` | Liveness probe |
| `GET` | `/actuator/health/readiness` | Readiness probe |
| `GET` | `/actuator/metrics` | Metric discovery |
| `GET` | `/actuator/prometheus` | Prometheus scrape endpoint |
| `GET` | `/v3/api-docs` | OpenAPI JSON |
| `GET` | `/swagger-ui/index.html` | Swagger UI |

With `MANAGEMENT_SERVER_PORT=8081` (set on Kubernetes and in the observability stack) the `/actuator` endpoints move
to that in-cluster port and need no session there; without it they stay on the application port and everything but
health and info requires `ROLE_ADMIN`. See [docs/operations.md](operations.md).

API errors use a consistent JSON shape and include the OpenTelemetry trace id, which is also returned in the
`X-Trace-Id` header (send a W3C `traceparent` header to join an existing trace):

```json
{
  "code": "VALIDATION_FAILED",
  "message": "Request validation failed",
  "trace_id": "4bf92f3577b34da6a3ce929d0e0e4736",
  "status": 400,
  "path": "/signup",
  "timestamp": "2026-05-07T05:00:00Z"
}
```

The trace id always finds the request's log lines, but prod records only about one trace in ten; a request sent with
a `traceparent` whose flags are `01` is always recorded ([docs/operations.md](operations.md) section 1, "Traces").

The errors Spring MVC answers through Spring Boot's error page get Spring Boot's answer instead, for a signed-in and an
anonymous caller alike: an unsupported `Content-Type` (`415`), an exception no handler covers (`500`), and an `Accept`
header the API has no converter for (`406`). Its body follows the `Accept` header. A client that prefers `text/html`,
as a browser loading the URL as a page does, gets Spring Boot's Whitelabel HTML page, which shows the status, its
reason and the time but no message or stack trace. Otherwise a header that allows JSON (`*/*` does) gets a JSON body
with `timestamp`, `status`, `error` and `path` and no `code`, `message`, `trace_id` or stack trace, and one that allows
no type the API writes, such as `application/xml`, `application/yaml` or `text/plain`, gets no body. Such a `500`
still carries `X-Trace-Id`, and the server logs the exception's stack trace with that trace id
([docs/operations.md](operations.md) section 1, "Logs").

A body that cannot be read is `400 BAD_REQUEST` with the message `Malformed or missing request body`: a required body
that is missing, invalid JSON, or a fraction (`1.5`, also `1.0`) for a whole-number field such as a quantity or an id,
which Jackson would otherwise cut to its whole part before validation
(`spring.jackson.deserialization.accept-float-as-int: false`), or a body over 1 MiB, which Jackson refuses once it has
read that much (`spring.jackson.factory.constraints.read.max-document-length`, the Ingress's `proxy-body-size`; see
[Security and Abuse Controls](correctness.md#security-and-abuse-controls)). Three handlers accept a missing body at
the MVC boundary. `POST /payments/checkout` then returns `400 BAD_REQUEST` with the message `Payment details are required`.
`POST /cart/checkout` proceeds without a cart version check and `POST /after-sales/cases/{caseId}/escalate` without a note.

On PostgreSQL, a U+0000 (NUL) in a free-text field the server stores in a column of its own, such as an after-sales
description or note, a merchant's reject reason, an arbitration note or a rider's phone, is `400 BAD_REQUEST` with the
message `Text must not contain the NUL character`, and the request stores nothing: PostgreSQL refuses the character in
text (SQL state 22021) and the write's transaction rolls back. H2 stores it. A field the server trims (the notes, the
reasons and the phone) drops a NUL at either end first, as it drops a space, so there only one inside the text gets this
answer. Signup and staff names refuse the ASCII control characters (U+0000 to U+001F, U+007F) before that, with
`400 VALIDATION_FAILED` on both databases; U+0080 to U+009F pass. Two free-text fields take a NUL on both databases:
the `reason` of `POST /admin/outbox/events/{id}/abandon`, which is kept only in the audit entry's JSON `details`, where
the NUL is written as the escape `\u0000`, and the `cardholder_name` of `POST /payments/checkout`, which is only checked
for being blank and is never stored.

`POST /login`, `POST /signup`, `POST /admin/merchants` and `POST /admin/riders` answer `503 SERVICE_UNAVAILABLE` with
`Retry-After: 1` while password hashing is busy, that is while every password-hash thread is taken and their queue is
full. The password was not judged and nothing was written, so the same request can be sent again: a signup or a
provisioning created no login, and a login got no session and counted no failed attempt (see
[Security and Abuse Controls](correctness.md#security-and-abuse-controls)). A busy database answers `503` as well
([docs/operations.md](operations.md) section 1, "Logs").

A signed-in request, a login or a logout answers the same `503` with `Retry-After: 1` when Redis cannot read or save its
session. If only the save failed, the request has already done its work, so repeat a write that takes an
`Idempotency-Key` with the same key.
