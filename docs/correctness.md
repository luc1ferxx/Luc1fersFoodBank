# Correctness Model

## Dead-letter replay

A broker acknowledgment (`REPLAYED`) records publication. It does not prove every consumer applied the event.
The sender adds the stored row ID and claim number in the `onlineorder-dlt-replay` Kafka header. The recoverer
preserves the header. A downstream failure must match the row, topics, normalized key and payload. A conditional
update checks the attempt number again in SQL. Only the current attempt can move a replay to `REPLAY_FAILED`,
including when the payload is invalid JSON. Delayed failures from earlier sends are audited as
`dead_letter.failure_ignored`. A missing or malformed header uses original-delivery deduplication and cannot
fail a later attempt. Each consumer still needs its own transactional deduplication.

## Checkout

- Checkout requires an `Idempotency-Key` header of at most 255 characters (a longer one is `400`, as for the order and after-sales commands).
- The backend stores one durable idempotency record per customer, checkout scope, and key.
- While the key is retained, a successful replay returns the original order in its current state.
- [Cart confirmation](cart-confirmation.md) binds a new request to the snapshot the customer saw. The order
  of checks matters. Lock the authenticated account’s cart and verify its ID. Check a successful replay
  against its original request before comparing a new confirmation with the current locked cart. Changes on another device cannot silently reprice a versioned checkout.
- Reusing the same key with a different request fingerprint returns a conflict.
- The checkout fingerprint includes the confirmed cart version when supplied. The payment component hashes the
  customer, the cardholder name, the card's last four digits and the expiry. The checkout keeps the fingerprint
  in `idempotency_requests.request_hash` for `CLEANUP_IDEMPOTENCY_RETENTION` (3d). Including the full card number
  in an unkeyed hash would allow someone who knows the BIN and Luhn digit to try the remaining digits.
  A retry that changes only the middle digits of the card number matches the same request.
- Checkout locks the cart row, creates the order, snapshots order items, writes the outbox event, clears the cart, stores the idempotency result and, last, takes the stock of limited items ("Stock" below), in one database transaction.
- If the transaction fails before commit, all checkout writes roll back together.

```mermaid
sequenceDiagram
  participant UI as React UI
  participant API as Spring Boot
  participant DB as PostgreSQL
  participant Kafka as Kafka

  UI->>API: POST /payments/checkout + Idempotency-Key + expected_cart_id + expected_cart_version
  API->>DB: lock cart row
  API->>DB: replay matching success or check the locked cart version
  API->>DB: check stock of limited items (no lock)
  API->>DB: create order and item snapshots
  API->>DB: write outbox event
  API->>DB: clear cart
  API->>DB: store checkout result
  API->>DB: take stock (conditional UPDATE, ascending id)
  API-->>UI: order response
  API->>Kafka: publish event after commit
```

## Stock

A menu item can have a stock limit, and checkout never sells more than it (V15, `StockService`). Customers never see
the stock: a short item fails checkout with `409 OUT_OF_STOCK` and a message that names the item but no number, which
would be stale by the time it is read.

- **Model.** `menu_items.stock_remaining` is a nullable counter: `NULL` means unlimited (every item was so before
  V15), and `chk_menu_item_stock_remaining_non_negative` keeps it at 0 or above. Checkout marks each order line that
  took stock (`order_history_items.stock_reserved`), and a cancel gives back the marked lines only. Working out what
  to give back from the order's lines and the item's current limit instead would be wrong whenever the limit changed
  in between: an order placed while the item was unlimited, or before V15, would give back stock it never took.
  Neither column is on an entity or a catalog DTO (only the admin's `MenuItemStockDto` carries the stock): `@Query`
  methods of `MenuItemRepository` and `OrderHistoryItemRepository` read and write them, so the cached menu is
  unchanged. V15 adds no foreign key to `menu_items` ([ADR 0001](adr/0001-order-sharding.md)).
- **Check early.** Right after the cart's single-restaurant check, before the order is written, `requireInStock` reads
  the cart's limited items and what is left of each in one unlocked query. The repository returns a projection
  of ID and quantity sorted by ID. A line that wants more fails the checkout at once,
  so the checkouts of a sold-out item cost a few reads and lock no item.
- **Optional per-item admission.** On a fresh checkout, `HotItemAdmission` tries a local permit for each
  configured item the precheck found limited, in ascending ID order. It never waits. A refusal releases partial
  acquisitions and rolls the checkout back with `503 STOCK_BUSY` and `Retry-After: 1`. Retry the same confirmation
  with the same idempotency key. On admission, transaction completion releases the permits even after rollback.
  The limit is per JVM and a replay needs no permit. A limit that changes during checkout is still covered by
  the final database check. See the [mixed workload](../load-tests/resilience/stock/README.md).
- **Take late.** The stock is taken last, after the order, its lines, its event, the emptied cart and the stored
  idempotency result, right before the checkout commits: `reserve` reads the limited items again (a limit may have
  been set since) and, in ascending id, runs
  `UPDATE menu_items SET stock_remaining = stock_remaining - :quantity WHERE id = :id AND stock_remaining >= :quantity`.
  A changed row marks the order's line. No changed row means the item is short: `409 OUT_OF_STOCK`, and the whole
  checkout rolls back, the stock already taken for other lines included (unless a re-read finds the limit removed
  meanwhile: the item is then unlimited and takes nothing). Taking last keeps a hot item's row locked only from the
  take to the commit, not while the order is written, and nothing follows the take: the checkout runs no statement
  after `reserve`, and its success counter and "Checkout completed" log line run once it has committed
  (`AfterCommit`).
- **Why it cannot oversell.** The `UPDATE` locks the row, so the takes of one item queue behind each other. Under READ
  COMMITTED, when a take had to wait for the lock, PostgreSQL checks its `WHERE` again against the row the previous
  take committed, so a take succeeds only while enough is left; no step reads the stock and writes it back later. The
  check constraint is the backstop: a write that would go below zero fails, whatever the code does.
- **No deadlock.** Checkout locks the cart row, the idempotency row and the new order's rows, then the `menu_items`
  rows in ascending id. A cancel locks its command's row (the idempotency, merchant inbox or deadline row), the order
  row and the after-sales rows, then the `menu_items` rows in ascending id. As every transaction takes the
  `menu_items` rows last and in ascending id, one that waits for an item row holds nothing the row's holder still
  needs, so no cycle can form; no main code locks an item row with `SELECT ... FOR UPDATE`. The take's lock (`FOR NO
  KEY UPDATE`) does not block the `FOR KEY SHARE` that adding the item to a cart takes through the cart line's foreign
  key, since `stock_remaining` is in no unique key.
- **Waiting on a hot item.** The early check refuses a checkout only once the item is already short, so while stock
  lasts every checkout of it reaches the take and queues on its row, holding its pooled connection, its cart row and
  its idempotency row while it waits, and each take keeps the row until its checkout commits. A cart with two hot
  items holds the lower one's row while it queues for the higher one, so their queues chain, and cancels queue for the
  row too, holding the order row and their command's row. A request that waits longer than `lock_timeout` (3 s)
  gets `503 SERVICE_UNAVAILABLE` with `Retry-After: 1`: its transaction rolled back, so a retry with the same
  `Idempotency-Key` is safe. The pool's `connection-timeout` (2 s) is shorter, though, so when checkouts of one item
  arrive faster than its row commits them, the waiters can fill the pool (30 connections by default, 18 or 20 on the
  Kubernetes pods, shared with the Kafka listeners, the outbox publisher and cleanup) first, and unrelated requests on
  that instance then get a 503 too, logins included, which then count no failed attempt
  ([docs/operations.md](operations.md) section 1).
- **Measured.** `load-tests/stock-race.js` against the stack of `load-tests/catalog-bench.compose.yml` (Kafka off),
  on the laptop of the README's "Measured" section, with the build that added V15, whose checkout began with a
  customer lookup on a connection of its own and stored the idempotency result after the take: 400 buyers, each with
  one unit in the cart, paid at the same instant for an item limited to 100. In each of three runs exactly 100 were
  paid, the other 300 got `409 OUT_OF_STOCK`, no other request failed and the item ended at 0. All 400 checkouts were
  answered within 0.26-0.37 s of the start (p95 of one checkout 260-360 ms, as all 400 arrive at once and share the
  30 pooled connections), well inside the pool's `connection-timeout` and `lock_timeout`.
  Run again on 2026-12-03 with the build that keeps the customer id in the session and stores the idempotency result
  before the take, next to the build before it, three runs each: exactly 100 paid and 300 `409 OUT_OF_STOCK` in every
  run of both, all 400 answered within 0.22-0.34 s instead of 0.28-0.41 s (p95 of one checkout 212-327 ms instead of
  267-400 ms), and no sign-in got the hashing `503`.
  A checkout without limited items costs two more primary-key reads (the early check and the take each read which
  items are limited): with `load-tests/order-flow.js` at 300 VUs for 30 s on the same stack, two runs each before and
  after V15, the throughput stayed at about 790 req/s, the checkout's median at about 7 ms, and its p95 went from 13
  to 15-16 ms. (k6's own summary rate, about 515 req/s, also divides by the setup that signs up the 300 users, about
  18 s of sequential password hashing; the 790 counts only the requests of the timed run.)
- **Idempotent replays.** A matching replay returns the original order before either stock check and never takes
  stock twice. Retry a lost response with the original `Idempotency-Key` and `expected_cart_version`.
  A `409 OUT_OF_STOCK` rolls back the new idempotency record. If the customer lowers the quantity, the UI sends
  the newly confirmed cart version with a fresh key.
- **Giving back.** Every move into `CANCELLED` (a customer's or an admin's cancel, a merchant's reject, the payment and
  accept timeouts) goes through `OrderService.applyTransition`, under the order's row lock and a compare-and-set on its
  status. There `release` gives each marked line's quantity back to its item, if the item still has a limit, and clears
  the marks. `CANCELLED` is final, so a cancel gives back exactly what its order took, once, and without marks a
  second call would give nothing. The exception is a paid order the rider has picked up: the food is gone, so its
  cancel gives nothing back (the `orders.picked_up_at` read of the refund rule, made once under the same lock).
  A new pickup writes that timestamp in the delivery transaction through `OrderLifecycleCommands.confirmPickup`.
  Whoever locks the order first determines whether pickup is permitted and whether stock can be returned.
- **`PLACED` orders hold stock too.** `POST /cart/checkout` takes stock like `POST /payments/checkout`, because an
  admin can mark a `PLACED` order paid (`ADMIN_MARK_PAID`): if only paid checkouts took stock, that path would oversell.
  Payment keeps the stock reserved. A cancellation before pickup returns it, including a payment timeout
  (`app.fulfilment.payment-timeout`, 15m, which needs Kafka). No payment is needed to place such an order, so
  `POST /cart/checkout` is admin-only (`AppConfig`; the UI never calls it): unpaid orders are an admin's tool, for
  example for a phone order. Open to every login, it would let any account take an item off sale for free, since one
  cart line can ask for the whole remainder (a line can hold 1,000,000 units, the largest limit an admin can set) and
  hold it until the payment timeout, which never comes on `h2`. A customer's attempt is `403` and takes nothing, so a
  customer holds stock only with a paid order.
- **Admin API.** `GET`, `PUT` (`{"remaining": 10}`, from 0 to 1,000,000) and `DELETE` on
  `/admin/menu-items/{menuItemId}/stock` read, set and remove a limit ([API](api.md#admin-and-recovery-apis)). A limit
  is an absolute value: how many can still be ordered. The three are admin-only (`/admin/menu-items/*/stock` in
  `AppConfig`, every method), `PUT` and `DELETE` share the `admin-catalog` bucket, and a change is audited as
  `menu_item.stock.update` (`restaurant_id`, `limited` and, when limited, `remaining`); the same value again writes
  nothing. They evict no cache, since nothing cached shows stock, and `GET` reads the primary, as checkout does.
- **Alternatives not taken.**
  - `SELECT ... FOR UPDATE`, then `UPDATE`: the same serialization and outcome, with the row locked for two statements
    and a round trip instead of one.
  - An optimistic version column: under contention most writers lose the compare-and-set and retry, so a popular item
    turns into a stream of retries.
  - Redis `DECR` or a Lua pre-deduction: fast, but a second source of truth outside the order's transaction. A crash
    or a rollback between the two leaves them apart, so it needs reconciliation.
  - A distributed lock: a new dependency with its own failure modes (expired leases, a Redis outage) for what the row
    lock already serializes inside the order's transaction.
  - A queue per item: every order of the item waits for one consumer, and checkout becomes asynchronous.
- **After sharding.** `menu_items` stays in the global database while orders move to shards (ADR 0001), so the take
  and the give-back can no longer commit with the order: checkout reserves the stock globally first, the order commits
  on its shard, and a confirm settles the reservation. An unconfirmed reservation can expire. A cancellation
  releases the stock only before pickup.

Known limits are in [docs/limitations.md](limitations.md), the V15 rollout in [docs/operations.md](operations.md)
section 14. Tests: `StockServiceTests`, `StockH2IntegrationTests` and `StockPostgresIntegrationTests`
([docs/testing.md](testing.md)), and end to end `load-tests/stock-race.js`, which races more buyers than there is
stock for one item (usage in its header). Its buyers all sign in at the same moment, before the race, and a buyer
repeats a sign-in that was refused because password hashing was busy ("Security and Abuse Controls").

## Money and currency

- **One type for arithmetic.** Cart, checkout and payment code compute with `Money`
  (`backend/src/main/java/.../money`): a `BigDecimal` amount at scale 2 plus an ISO 4217 `Currency`. Sums and
  multiples by a quantity are exact; where rounding is needed (a rate) it is `HALF_EVEN` to the currency's minor unit,
  so rounding many amounts has no upward bias. `Money.of` never rounds silently: 1.005 USD or 500.50 JPY is an error.
  It checks the range (`MoneyOverflowException` beyond 9,999,999,999.99) and then the decimal places before it scales
  an amount, and writes a refused one with `toString()`, so an amount it cannot hold fails at once: `setScale` needs
  over half a minute for 1e-100000000, and `toPlainString()` of 1e-999999999 is a billion characters. The notification
  consumers build `Money` from event amounts, which the event contract checks as doubles, where 1e-999999999 is 0.
  Adding amounts of two currencies throws `CurrencyMismatchException`. Nothing on the money path uses `double` or
  `float` (the cart total used to be summed through `CAST(... AS DOUBLE PRECISION)`; it is now the `Money` sum of the
  lines).
- **Storage (V11).** Every amount is `NUMERIC(12,2)` with a non-negative check (largest 9,999,999,999.99) and has a
  `currency CHAR(3)` next to it, checked to be three upper-case letters: `restaurants`, `menu_items`, `carts`,
  `order_items`, `orders`, `order_history_items`, `merchant_orders`. The supported currencies are the rows of the
  `currencies` table (code and ISO 4217 minor units: USD, EUR, GBP and 20 more with 2, JPY and KRW with 0; never BHD,
  KWD or XXX, which `Money` rejects), and `restaurants.currency` references it; a JPY or KRW menu price must be whole.
  So the database holds no amount or currency that `Money` would refuse. Existing rows became USD; V11 stops, naming
  the rows, rather than round an existing amount with sub-cent digits (`docs/operations.md` section 10, which also has
  the rollout: no pods of the previous release next to it).
- **One currency per restaurant, cart and order.** A restaurant prices its menu in one currency, and composite keys
  make the database enforce the rest: a menu item has its restaurant's currency, a cart line its menu item's and its
  cart's. A cart is single-restaurant, so it is single-currency; an empty cart takes the currency of the next item
  added (and keeps its last currency while empty). Checkout copies the cart's currency onto the order and its items.
- **API.** Every amount keeps its name and JSON number and gets a sibling `currency`: `price` + `currency` on menu
  items, cart lines and order items, `total_price` + `currency` on carts, orders and merchant orders, plus the
  restaurant's `currency`. `PATCH /admin/menu-items/{id}` takes a `price` in the restaurant's currency only (an
  optional `currency` must match it, `400 CURRENCY_MISMATCH`; a JPY price with cents is `400 INVALID_AMOUNT`), from 0
  to 99,999,999.99 with at most two decimal places (`400 VALIDATION_FAILED` otherwise). The top is a `@DecimalMax`:
  Hibernate Validator's `@Digits(integer = 8)` computes precision - scale in an int, which 1e2147483647 wraps, so it
  lets that price through. A cart whose total would exceed the column is refused with `400 CART_TOTAL_TOO_LARGE`.
- **Events.** Order events carry the order's currency once, as `data.currency`; their line items carry none. A
  consumer reads an event without one (published before V11) as USD.
- **Frontend.** The DTO decoders validate every `currency` (`fieldsOf().currency`, a branded `CurrencyCode`; a
  response without one is USD), `formatMoney` in `src/lib/format.ts` is the only formatter (`Intl.NumberFormat`,
  `en-US`, the currency's own decimals: $12.78, €0.50, ¥950), and `lineTotal` multiplies a price by a quantity in
  integer hundredths.

## Timestamps and time zone

- **The server runs in UTC.** `OnlineOrderApplication.main` makes UTC the JVM's default zone before Spring starts,
  whatever the host, the image or `-Duser.timezone` say; the Gradle `test` task and `bootRun` start their JVM in UTC
  too, since tests do not run `main`. Every timestamp is a `LocalDateTime` from `LocalDateTime.now()` in a `TIMESTAMP`
  column, so it is UTC wall-clock time, and the PostgreSQL driver opens each session in the JVM's zone, so
  `CURRENT_TIMESTAMP` stored into a `TIMESTAMP` column (column defaults, the login lockout, the demo seed) is UTC as
  well (`ServerTimeZoneTests`, `ServerTimeZonePostgresTests`).
- **The JSON keeps its format.** Timestamps are still ISO dates and times without an offset
  (`"2026-10-20T12:00:00"`, with fractional seconds when there are any); they mean UTC.
- **Frontend.** `parseTimestamp` in `src/lib/format.ts` is the only parser of backend timestamps (ESLint rejects
  `Date.parse` and `new Date(value)` elsewhere): an offset-less date and time is read as UTC, one with `Z` or an offset
  keeps it. `formatDateTime` shows the time in the browser's zone and locale, and countdowns and deadline checks are
  exact whatever the browser's zone. The UI tests run in `America/New_York` against a fake backend that writes UTC,
  so reading a timestamp as local time fails them.
- **Times inside texts name their zone.** A deadline the backend writes into a message, a notification
  (`"Reply by 2026-10-23 16:00 UTC"`) or a 409 (`AFTER_SALES_DEADLINE_PASSED`, `AFTER_SALES_NOT_ELIGIBLE`: `"... passed
  at 2026-10-23T16:00:00 UTC"`), ends with `UTC`, since the UI shows messages as they come next to times it converts.
  Notifications stored before keep their unlabelled text.
- Rows written earlier by a server in another zone keep that zone's wall-clock time (`docs/operations.md`
  section 3).

## Order State

Allowed transitions:

```text
PLACED -> PAID / CANCELLED
PAID -> ACCEPTED / CANCELLED
ACCEPTED -> PREPARING / CANCELLED
PREPARING -> COMPLETED
COMPLETED and CANCELLED are terminal
```

Status changes and their outbox events commit together. Invalid transitions fail without side effects.

The order, delivery, after-sales case and refund lifecycles are each declared once with the generic `StateMachine` of
`io.github.luc1ferxx.foodbank.statemachine` (`model.OrderStateMachine`, `fulfilment.dispatch.DeliveryStateMachine`,
`aftersales.AfterSalesStateMachine`, `aftersales.RefundStateMachine`). A declaration names, per trigger (a command or an
event), the states it fires from, its target (or `stay()` for an internal transition such as a reassignment), the actor
types allowed, its guards, and when it already happened (a retry that answers unchanged). `build()` refuses an invalid
table at class initialization, listing every problem: a trigger declared twice or not at all, a transition out of a
terminal state, a state no initial state reaches or that cannot reach a terminal one. `decide()` is pure; the service
locks the row, decides, and writes the new state with a compare-and-set on the state it read (`CompareAndSet`: any row
count but 1 rolls back). `toMermaid()` draws a machine; the tests pin each drawing. Moving the order and delivery paths
onto the declarations kept their 409 codes and messages, no-ops, history, events and audit as they were. Design and
implementation record: [ADR 0002](adr/0002-after-sales-state-machine.md).

At checkout `CartService` writes the order and its first `order_status_history` row. Every later status change goes
through `OrderService` (`OrderLifecycleCommands` for the fulfilment modules) and moves `orders.updated_at` in the same
transaction as its history row. Pickup sets `orders.picked_up_at` without changing order status, `updated_at` or status
history. A row records `from_status` (null for the creation),
`to_status`, who did it (`actor_type` `CUSTOMER`, `ADMIN`, `MERCHANT`, `RIDER` or `SYSTEM` for timeouts, and
`actor_id`), the cancel `reason` and the request's trace id. `actor_id` depends on `actor_type`: the `customers.id`
of the login for `CUSTOMER`, `ADMIN` and `MERCHANT`, the `riders.id` for `RIDER` (from `delivery.delivered` for
completion), null for `SYSTEM`. A delivered order completed from `ACCEPTED` records both
steps for the rider, also when an admin marked the delivery delivered through `/admin/deliveries` (the audit log
records that admin). Same-status no-ops and idempotent retries write nothing. `GET /orders/{orderId}/history` serves
it; orders placed before V7_1 start with one `SYSTEM`/`backfill` row.

Admin actions (status changes, outbox retries and abandons, dead-letter replays, catalog edits and stock limits,
merchant and rider provisioning and activation, delivery reassignment, the simulated rider actions, after-sales
arbitrations and refund retries) and the riders' own changes (going on or off duty, picking up and delivering through
`/rider/**`) are also written to `audit_log` by `AuditLogService.record` in the action's transaction: the login
(`actor_customer_id`, the customer id of the admin's or the rider's login), the role (`ROLE_ADMIN`, `ROLE_RIDER`), the
action, its target, a JSON `details` object and the trace id. The actions are `order.status.update`,
`outbox_event.retry`, `outbox_event.abandon`, `dead_letter.replay`, `dead_letter.failure_ignored` (recorded by the
system: role `SYSTEM`, no customer id), `menu_item.update`, `menu_item.stock.update`,
`restaurant.update`, `merchant.create`, `merchant.update`, `rider.create`, `rider.update`, `rider.availability`,
`delivery.picked_up`, `delivery.delivered`, `delivery.reassign`, `after_sales_case.arbitrate` and `refund.retry`
(`AuditActions`); staff entries carry the login's customer id and email,
never a password. Refused actions add no entry, and neither do a retry of `PATCH /orders/{id}/status` with the same
`Idempotency-Key` or a repeated action that changes nothing (the same flag again, a delivery move that already
happened). Two requests are recorded even when they change nothing: an admin's `PATCH /orders/{id}/status` to the
status the order already has, with a new key, writes an entry with `details.changed = false` (and no status history
row), and a catalog edit (`PATCH /admin/menu-items/{id}` or `/admin/restaurants/{id}`) writes one that lists the
fields the request set, whether or not their values differed. Every dead-letter replay request that is not refused is recorded with its outcome (`REPLAYED`,
`REPLAY_FAILED`, or `ALREADY_REPLAYED` when the event had been replayed before and nothing was sent). All keys are
64-bit (`BIGINT`) since V7; see [docs/operations.md](operations.md) section 7 for the rollout of these migrations,
which must not run next to pods of an older version.

## Outbox and Kafka

- Order events are inserted into `outbox_events` inside the same transaction as the order change, after the event was
  checked against its published schema ("Event contracts" below).
- Each event gets the next sequence of its aggregate (`aggregate_sequence`, the envelope's `sequence`: 1, 2, 3, ... per
  order, delivery, merchant order or after-sales case, in commit order).
- A scheduled publisher claims `PENDING` or stale `PROCESSING` rows with `FOR UPDATE SKIP LOCKED`, but only the head
  of each aggregate: an event waits while an earlier event of its aggregate is `PENDING`, `PROCESSING` or `FAILED`. So
  an aggregate's events reach Kafka in sequence order, one acknowledgement after the other, across publisher instances.
- Each claim writes a token of its own (`claim_token`, V13), and every outcome below is written only while the row is
  still `PROCESSING` under that token. A publisher whose claim expired mid-batch (`app.outbox.claim-timeout`) can then
  neither undo a publish by the instance that reclaimed the event nor release that instance's claim; its event may
  still be sent twice, which consumers deduplicate.
- Successful publish marks the row `PUBLISHED`.
- Retryable failures return to `PENDING` until `app.outbox.max-attempts`.
- Max-attempt failures become `FAILED` and require admin retry after the root cause is fixed; until then the later
  events of the same aggregate wait (`onlineorder_outbox_blocked_aggregates`, alert `OnlineOrderOutboxAggregatesBlocked`).
  An event that can never be published is abandoned instead (`ABANDONED`, audited): its consumers never receive it and
  the later events go out ([docs/operations.md](operations.md) section 8).
- After publishing a head the publisher claims again in the same run when its aggregate has a next event waiting, so a
  backlog of k events of one order goes out in one run rather than one per publish interval.
- Consumers use `processed_events` to deduplicate at-least-once Kafka delivery, and the consumers that keep
  per-aggregate state skip events older than the last one they applied ("Out-of-order events"). On PostgreSQL the
  table is partitioned by month, so no unique constraint spans it; the mark is serialized per key with an advisory
  lock and checked across all partitions (see [Data Tier](data-tier.md#data-tier)).
- Notification creation also has a database uniqueness safety net.

## Event contracts

Every event on `order-events`, `delivery-events`, `merchant-events` and `after-sales-events` has a published, versioned
JSON Schema (draft 2020-12) under `backend/src/main/resources/event-schemas/`:

```text
event-schemas/
|-- catalog.json                       every event type: its topic and schema versions (INITIAL, BACKWARD, BREAKING)
|-- SHA256SUMS                         checksum of every published schema file
|-- common/envelope/v1.json            event_id, event_version, event_type, aggregate_type, aggregate_id, sequence,
|                                      occurred_at, correlation_id, idempotency_key, data
|-- common/order-data/v1.json          order event data; money amounts with an optional ISO 4217 currency next to them
|-- common/order-data/v2.json          v1 plus the optional order_no (the public order number, a string)
|-- common/delivery-data/v1.json       delivery event data
|-- common/after-sales-case-data/v1.json  the whole after-sales case after its step, lines with their currency
|-- order-events/<event_type>/v1.json      order.created ... order.cancelled (data.status fixed per type)
|-- order-events/<event_type>/v2.json      the same on order-data v2 (BACKWARD); what the producer writes since V14
|-- delivery-events/<event_type>/v1.json   delivery.assigned ... delivery.reassigned
|-- merchant-events/merchant.order_received/v1.json
|-- merchant-events/merchant.order_received/v2.json  optional accept_by, BACKWARD
`-- after-sales-events/<event_type>/v1.json  aftersales.case_opened ... aftersales.case_closed
```

The JSON is snake_case with nulls omitted (the application ObjectMapper). `event_version` names the schema version of
the event's type the producer wrote; the payload records (`messaging.OrderEventPayload`, `OrderEventItem`,
`DeliveryEventPayload`, `MerchantEventPayload`, `AfterSalesCasePayload`) belong to the contract and no longer reuse
REST DTOs. V1 is the shape the events already had plus two optional fields: `sequence` (absent on events written
before V9) and `currency` on the order total and on each item price (absent until orders carry a currency). The six
order events are at v2, a `BACKWARD` version that adds the optional `data.order_no`: the order's public number as a
JSON string (it exceeds 2^53), which the merchant inbox and dispatch keep so that the merchant and rider consoles can
show it (V14). Consumers read a v1 event as one without a number, and a consumer that knows only v1 reads a v2 event
as a v1 one (see the rules below); [docs/operations.md](operations.md) section 8 has the rollout.

For `merchant.order_received` v2, the merchant inbox publishes the optional UTC acceptance deadline
it stored. Absence means no deadline was scheduled at receipt. A v1 event still uses the timeout consumer's
fallback calculation. Deploy the new timeout consumer first to preserve the original decision when settings
change between receipt and processing. See [merchant inbox rollout](fulfilment.md).

The description of the published `aftersales.case_opened` v1 schema says an `ORDER_CANCELLED` case approves the order
total. Since V12_4 that holds except for a customer's cancel after the pickup, whose case still requests the total but
approves and refunds only a share (ADR 0002 section 27, follow-up 17). No property changed, so no new version was
published (a published schema file never changes): read what a case refunds from `approved_amount` and
`refunded_amount`, never from `requested_amount`.

**Validation.** `EventContracts` (networknt json-schema-validator 3.x, the line built on Jackson 3, so events are
checked as `tools.jackson` trees without a second JSON library; schemas refer to each other by `$id` under
`https://onlineorder.example/event-schemas/`, mapped to the classpath, so nothing is fetched over the network):

- Producer: `OrderEventOutboxService.enqueueEvent` serializes the envelope with its sequence and checks it against the
  exact published version it declares, in the producing transaction. An invalid event, an unpublished type or version,
  or a type sent to the wrong topic is a bug: `EventSchemaViolationException` rolls the transaction back (the request
  fails), the violations are logged as an error and `onlineorder_events_schema_violations_total{side="producer"}`
  counts it.
- Consumer: every listener reads its record through `EventContracts.read`. A record that is not JSON or breaks its
  schema throws `EventSchemaViolationException`, which the listener error handler classifies as not retryable: it goes
  to the DLT on the first attempt, with the violations in `dead_letter_events.error_message`
  (`side="consumer"`). A version newer than the instance knows is checked against the latest version it knows (schemas
  are open, so a compatible addition passes); an unknown event type only against the envelope, and the consumer skips
  it as before.

**Evolution rules** (checked by `EventSchemaContractTests` in the backend CI job, and by the "Published event schemas
are append-only" step of `config-lint` on pull requests):

- A published schema file never changes and is never deleted: `SHA256SUMS` lists its checksum. Change a contract by
  adding the next version file, `v<N+1>.json`, with its line in `SHA256SUMS` and its entry in `catalog.json`.
- `BACKWARD` versions only add optional properties. The test keeps sample events of every version under
  `backend/src/test/resources/event-samples/<topic>/<event_type>/v<N>/` and checks a `BACKWARD` version both ways
  against the versions before it (back to the last `BREAKING` one): it must accept their samples (new consumers read
  old events), and they must accept its samples, because a consumer that does not know the new version yet checks its
  events against the latest version it knows. That is what lets producers move to a `BACKWARD` version before every
  consumer knows it.
- Anything else (a removed, renamed or newly required property, a changed type or meaning, and also a relaxed
  constraint such as a lower minimum or a wider enum, which older consumers would reject) is `BREAKING`, a new major
  version: consumers must accept N and N-1, so ship consumers that handle N first, then switch the producer, and keep
  N-1 in the catalog (the test enforces it) until no N-1 event can still arrive. Retiring a version means removing it
  from `catalog.json` once no event of it can be in flight (outbox retention, stored dead letters); its file stays.

**Adding or evolving an event:** write the schema file (`$schema` draft 2020-12, `$id` under the base IRI, `$ref` to
the envelope), list it in `catalog.json`, add its checksum (`shasum -a 256 <file>` in `event-schemas/`; the test
prints the line to add), add sample events, give the producer the version constant, and send the event through
`OrderEventOutboxService.enqueueEvent(topic, key, envelope)`. Roll a new version out in the order the rules above
give. [docs/operations.md](operations.md) section 8 shows how to mirror the schemas into a schema registry
(Confluent, Apicurio) without making the application depend on one.

## Catalog Caching

The public catalog reads go through a two-level cache (`backend/src/main/java/.../cache`).
The ordering page fetches `GET /restaurants` for summaries and `GET /restaurant/{restaurantId}/menu` for
the selected restaurant. On an empty cache this loads two entries regardless of how many restaurants exist.
The full `GET /restaurants/menu` still loads all menus. Editing a dish leaves the summary ETag unchanged.

| Level | Store | Lifetime | Scope |
| --- | --- | --- | --- |
| L1 | Caffeine, bounded, `recordStats` | `app.cache.l1.ttl` (30s) | one instance |
| L2 | Redis, typed JSON | `spring.cache.redis.time-to-live` (10m) +/- `app.cache.l2.ttl-jitter` (15%) | all instances |

- **Granular keys.** `restaurants::all` holds the restaurant list (basic fields) and `menu::<restaurantId>` holds one menu. `GET /restaurants/menu` is composed from them, with the same JSON shape as before. Redis keys are `onlineorder:cache:<version>:<cache>::<key>`, for example `onlineorder:cache:<version>:menu::3` for the menu of restaurant 3, where `<version>` is the cache's key version in `CatalogCaches` (`RESTAURANTS_KEY_VERSION`, `MENU_KEY_VERSION`; both `v2` today).
- **Typed serialization.** Each cache has its own Jackson serializer bound to `CatalogRestaurantDto` or `CatalogMenuItemDto`: no default typing and no `@class` in Redis. When a cached DTO changes shape, bump its version in `CatalogCaches`; old and new code then use different keys during a rolling deploy, and an entry that cannot be read (including one with unknown fields) is treated as a miss. The cache mapper keeps declaration order and strict reads on Jackson 3, so its JSON is byte for byte what the Spring Boot 3 (Jackson 2) instances wrote (`CatalogCacheSerializationTests`).
- **Stampede, avalanche, penetration.** Cached methods use `@Cacheable(sync = true)`, and the L1 loads each key once per instance while concurrent callers wait (single flight). The first caller puts an empty future into the L1 and loads outside Caffeine's map lock; the others wait on that future, and when the load fails they all get its exception instead of each retrying it (the next request loads again). No Redis read or database load runs inside `ConcurrentHashMap.compute`, where a virtual thread would pin its carrier and block every miss or write of a key in the same bin. Evictions, puts and reads without a loader never wait for a load in flight: a value whose entry was evicted during its load still answers the callers already waiting, but is neither kept in L1 nor written back to Redis. Redis TTLs are jittered so entries loaded together do not expire together. A menu request is first checked against the cached restaurant list. An id the list does not know gets one primary-key lookup in the database, at most once per `app.catalog.unknown-restaurant-recheck-interval` (1s) per instance: a restaurant inserted outside the admin API (SQL, a seed run) is served right away and the stale list is evicted, while a flood of random ids costs one lookup per second. Every other unknown id gets `404` from the cache, and nothing is cached for it.
- **Invalidation.** Admin writes update the database and delete the affected entries only after the transaction commits (`TransactionSynchronization#afterCommit`); a rollback deletes nothing. Deletion order is Redis, then the local L1, then a Redis pub/sub message (`onlineorder:cache:invalidation`) that makes the other instances drop their L1 copy. Instances clear their L1 whenever the subscription is (re)established, since messages sent while disconnected are lost; the L1 TTL bounds anything else that is missed.
- **Why cache-aside with delete-after-commit, not write-through.** Writing the new value into the cache from the write path means rebuilding the cached view (a whole menu) in the transaction, and two concurrent writers can store their snapshots out of order so the older one wins until the TTL. Deleting lets the next read rebuild from committed data. Deleting before the commit would let a reader cache the old row again. The remaining race is a reader that loaded the old row just before the commit and stores it just after the delete; a delayed double delete (`app.cache.delayed-double-delete`, 1s, `0` disables) removes that entry.
- **Redis failures.** A failed Redis read is a miss and a failed write, delete or publish is skipped; each is logged and counted in `onlineorder.cache.errors`, and requests are served from the database and L1. If Redis still answers reads but refuses the delete after an admin write and the delayed second one too, the old entry stays until its TTL (10m +/- 15%) ends. The same outage fails the session write, so the admin gets a `503` although the change is committed, and repeating the edit once Redis takes writes again deletes the entry. Startup does not need Redis: the invalidation subscription is retried in the background.
- **Hung or slow Redis.** A Redis that hangs instead of refusing connections makes every call wait for the 500ms command timeout (`spring.data.redis.timeout`). Without protection, every L1 miss would pay it twice (read and write-back), so a cold `GET /restaurants/menu`, composed of N+1 entries, would wait about (N+1) x 1s. A circuit breaker shared by the caches (`RemoteCacheCircuitBreaker`) therefore makes reads and write-backs skip Redis for `app.cache.l2.circuit-breaker.open-duration` (5s) after any Redis error, or after 3 consecutive calls slower than `slow-call-threshold` (200ms). Then one request probes Redis while the others keep skipping it, and a successful probe closes the breaker. An entry that cannot be deserialized does not count, since Redis answered. Deletes and invalidation broadcasts always go to Redis, because they keep it consistent with the database. A loaded value is written back after the callers waiting for the same key have it, so they are not held for the Redis write. `CatalogRedisHangIntegrationTests` pauses its Redis container and holds cold catalog reads of 43 restaurants to a 2.5s budget. Measured numbers are below the read benchmark: 0.53s instead of 44.6s.
- **What an outage still breaks.** Sessions also live in Redis, so during an outage authenticated requests (cart, checkout, admin catalog writes) are answered `503 SERVICE_UNAVAILABLE` with `Retry-After: 1` (`RequestTraceFilter`; [docs/operations.md](operations.md) section 1, "Logs"). Public reads (the catalog, the page and its static files) never look the session up, with a session cookie or without (`WebConfig`), so a signed-in user still gets pages and menus. The page's own `GET /me` fails, though, so the UI shows that user as a guest (and a new sign-in fails) until Redis is back and the page is reloaded or the user signs in again. With read replicas on, a signed-in user's catalog read that misses the cache looks the session up once for routing and then reads the primary (`ReadReplicaSessionStoreOutageTests`); a read without a session cookie never touches the session store.
- **HTTP caching.** All three catalog endpoints send `Cache-Control: max-age=30, public` (`app.catalog.http-max-age`) and a strong `ETag` (SHA-256 of the JSON body), and answer a matching `If-None-Match` with `304`. Besides them, the frontend's files under `/static/**` (`WebConfig`: a year and `immutable` for the hashed files, a day for the demo pictures; a `404` there keeps `no-store`, a `412` or `416` keeps the file's header) and the push stream (`GET /events/stream`, `no-cache`) replace Spring Security's `no-store`; `index.html` and every other response keep it, and CSP and the other security headers are unchanged.
- **Staleness budget after an admin write.** The writing instance serves the new data once the request returns (the rare reader race above lasts until the delayed second delete). Other instances drop their L1 copy when the pub/sub message arrives, or after the L1 TTL if it is lost. Browsers and shared caches may reuse a response for up to `max-age`.
- **Prices and checkout.** The cache only serves the catalog. Adding to the cart reads the menu item from the database and snapshots its price on the cart line (adding the same item again re-snapshots it), and checkout charges the cart-line snapshots. A price change therefore never reprices existing cart lines, a change of a line's quantity keeps its price too, and a client showing a cached menu for up to `max-age` still gets the current price when it adds the item.
- **Metrics.** Micrometer's cache meters with a `level` tag:
  - `cache.gets{level="l1", result="hit"|"miss"}`, plus `cache.puts`, `cache.evictions` and `cache.size` for L1.
  - `cache.gets{level="l2", result="hit"|"miss"|"error"|"skipped"}`: `error` is a Redis read that failed or timed out, and `skipped` is one not attempted because the breaker is open. A non-zero `skipped` rate means Redis is being bypassed.
  - `cache.load{level="l2", result="success"|"failure"}`: values loaded from the database because neither level had them. This is the database load. During an outage every L1 miss is an L2 `error` or `skipped` followed by a load, so the L2 miss count alone would look healthy.
  - `cache.puts{level="l2"}`, `cache.evictions{level="l2"}`, `onlineorder.cache.invalidations.received` and `onlineorder.cache.errors`.

  Overall hit ratio (reads that did not reach the database): `1 - sum(rate(cache_load_total{level="l2"}[5m])) / sum(rate(cache_gets_total{level="l1"}[5m]))`.

Read benchmark with `load-tests/catalog-read.js`: 50 VUs for 30s in a closed loop, half `GET /restaurants/menu` and half `GET /restaurant/{id}/menu`, on the demo data. PostgreSQL 16 and Redis 7.4 run in their own compose project, `load-tests/catalog-bench.compose.yml` (ports 45433 and 46379, nothing persisted); the backend runs from a boot jar on port 18080 with Kafka and rate limiting off. k6, the JVM and Docker Desktop shared one laptop with other builds running (load average 7 to 23), so compare the rows rather than reading the numbers as capacity. Each cell shows two alternating rounds. These ran on Java 17 with Tomcat's platform threads, the two-level-cache builds with the earlier L1 loader inside Caffeine's map lock (`master` had no L1); neither these nor the hung-Redis runs below were repeated after the move to virtual threads.

| Build | Throughput | p95 | p99 |
| --- | --- | --- | --- |
| Before (`master`): one Redis key for the whole catalog, menu endpoint uncached | 16.1k / 18.0k req/s | 5.52 / 4.40 ms | 9.17 / 7.47 ms |
| After: two-level cache | 52.5k / 55.6k req/s | 1.71 / 1.51 ms | 2.78 / 2.35 ms |
| After, with `If-None-Match` (every response a `304`) | 59.6k / 64.4k req/s | 1.38 / 1.26 ms | 2.14 / 2.01 ms |

In the second "after" round, L1 answered 5.0M cache reads with 8 misses, and only 4 reads reached PostgreSQL (`cache_load_total{level="l2"}`). The usage lines at the top of the compose file show how to repeat it; add `CONDITIONAL=true` to the k6 run for the `304` case.

Hung Redis, same setup with 40 extra restaurants (43 in all): `docker pause` on the Redis container and wait out the 30s L1 TTL before each cold request. "Next request" is sent right after the cold one.

| Build | Cold `GET /restaurants/menu` | Next request | Cold `GET /restaurant/1/menu` |
| --- | --- | --- | --- |
| `master` (no L1, menu endpoint uncached) | 1.04s | 1.03s | 0.02s |
| Two-level cache without the circuit breaker | 44.6s | 44.6s (L1 never warms) | 2.03s |
| Two-level cache with the circuit breaker | 0.53s (3 concurrent: 0.54s each) | 0.003s (L1 hit) | 0.52s |

With the breaker, a cold request pays one 500ms command timeout per open period (the first Redis read times out and opens the breaker), then loads from PostgreSQL. `master` paid none on the menu endpoint because that endpoint was uncached.

The frontend's files and the session, on 2026-12-11 (Java 21): the jar of `master` from before `WebConfig` and the jar with it, built from the same frontend, ran side by side with the `h2` profile, one throwaway Redis 7.4 and rate limiting off. The page views were taken in a Chromium browser, with an empty cache for each build's origin; a repeat view loads the page again right away, and once more after the catalog's 30s `max-age`. Bytes are the browser's resource timing (`transferSize`): each response's body as sent, gzipped or not, plus a flat 300 bytes the browser counts in place of its headers (a `304` counts 300). Session commands are Redis' own counts (`INFO commandstats`: `HGETALL`, `EXISTS`, `HMSET`/`HSET`, `PEXPIREAT`), reset before each request of a signed-in user; the outage rows are `docker pause` on Redis, with the menu still in L1 (a menu read that misses L1 first waits out one 500ms command timeout, as above).

| | Before | After |
| --- | --- | --- |
| A guest's first view: requests, bytes | 17, 353 KB (the JS bundle 298 KB) | 17, 123 KB (the JS bundle 89 KB) |
| Repeat view: requests that reached the server, bytes | 15, 342 KB | 2, 1.7 KB (after 30s: 4, 2.3 KB, the catalog answering `304`) |
| Session commands of each public read of a signed-in user: the page, the JS bundle, a demo picture, both catalog reads, a `404` | 6 | 0 |
| Session commands of `GET /me` and `GET /cart` | 4 | 4 |
| Redis paused: the JS bundle, and `GET /restaurants/menu` with the menu in L1 | `500` after 2.0s | `200` in 2-3 ms |
| Redis paused: `GET /cart` (answered `503` today, see "What an outage still breaks") | `500` after 1.5s | `500` after 0.5s |

## Read Replicas

Optional read/write splitting onto PostgreSQL streaming replicas, off unless `DATABASE_REPLICA_URLS` is set (details,
settings and failure modes: [docs/operations.md](operations.md), section 11):

- **Opt-in per service method.** Only read-only transactions declared by the application (`@Transactional(readOnly =
  true)` or `ReadOnlyTransactions`) read a replica: catalog loads behind the cache, the cart (`GET /cart`), order and
  notification lists, the merchant inbox, the rider's deliveries and the admin lists. Writes, locks, idempotency
  checks, outbox claims, consumers, Flyway, login and Spring Data's implicit CRUD transactions stay on the primary.
  The routing decision waits for the first statement (`LazyConnectionDataSourceProxy`), when Spring has marked the
  transaction read-only. The checkout refresh (`GET /cart?latest=true`) always reads the primary, even after a
  rejected checkout. Both cart reads take the version before the lines, so a cart that changes in between is refused
  with `409 CART_CHANGED` at the next write ([cart confirmation](cart-confirmation.md)).
- **Read-your-writes.** After a session commits a write, its reads use the primary for `sticky-window` (5s); the
  timestamp lives in the Redis-backed HTTP session, so it holds on every instance, and another session of the same
  user (a second device) reads the replica, at most `max-lag` behind. A request keeps the replica its
  first read used (or the primary, once it had to read it), and a session picks its replica by its cookie, so reads do
  not go backwards within a request, nor across a session's requests while its replica stays routable.
- **Lag guard.** A monitor compares each replica's replayed WAL position with the primary's twice a second, on a thread
  per replica. Routability is a deadline checked on every read: a replica gets reads only while its data is less than
  `max-lag` (2s) old, so a replica whose replay stalls drops out at that deadline however slow the monitor is; an
  unreachable, hung or promoted one drops out at its next check. Its reads fall back to the primary until it recovers.
  Gauges and alerts for lag and routability, and a counter of reads per pool and reason.
- **Merchant and rider authorization stays fresh.** Their active check reads the primary before the replica read, so a
  deactivation still takes effect on the next request.

## Security and Abuse Controls

- Authentication uses server-side sessions backed by Redis, under a namespace that carries the session format version (`onlineorder:session:v2`), so pods of two releases never read each other's sessions during a rolling update or rollback.
- A session remembers its login's customer id (`CustomerService.getCustomerIdByEmail`), so a request for the login's own data reads `customers` by email only on the session's first such request and again once that read is 5 minutes old. Two requests read the customer every time: `GET /me`, which needs the whole row, and the opening of a push stream (`GET /events/stream`), which keeps the recipients it opened with for its whole life (`app.push.stream-timeout`, 30 minutes), longer than a remembered id is trusted. The id and the time of its database read are two `java.lang.Long` session attributes named after the lower-cased email, so a second login sent with the same session cookie, whose session inherits the first one's attributes (`migrateSession()`), never gets the first login's id. The id is trusted only while the stored time is less than 5 minutes from the pod's clock, in either direction. With a time that is further away, missing or not a `Long`, the customer is read again, and the stored time is removed first: when that read fails (a missing customer is `404` as before, a busy database `503`), the session holds no time for the email, so no later request trusts an id it may still hold. A request without a session, and code outside a request, reads the database every time, and no session is created for the id. Nothing in the application changes a login's email or deletes a customer; a database restored or recreated under live sessions can leave a session with its old answer for up to 5 minutes after its last read ([docs/operations.md](operations.md) section 6). The merchant and rider active checks read the database on every request all the same. Tests: `CustomerServiceTests`, through the form login and a Redis session store `SessionCustomerIdTests`, and for the stream `PushStreamEndpointTests`.
- No CSRF token (`AppConfig`): the session cookie is `SameSite=Lax`, which a browser sends on no cross-site `POST`, `PUT`, `PATCH` or `DELETE`. It does send it on a top-level cross-site `GET`, so logout answers `POST` only: with CSRF off, Spring Security's default logout also takes `GET`, `PUT` and `DELETE /logout`, so a link from any site would sign the user out. A signed-in `GET`, `PUT` or `DELETE /logout` is an unknown path (`404`). `SameSite` does not cover a page on another host of the same site, such as `staging.onlineorder.example.com` next to `onlineorder.example.com` (`deploy/k8s`): its requests carry the cookie, so a plain form there could send any `POST` that needs no body and no custom header as the signed-in user, such as a merchant accepting an order or approving a refund, a rider marking a delivery delivered, or an admin replaying a dead letter. Nor does it cover login CSRF, a cross-site form that signs the victim in to the attacker's account, since a login needs no cookie. Fetch Metadata covers both (`FetchMetadataFilter`): a request whose method is not `GET`, `HEAD`, `OPTIONS` or `TRACE` and whose `Sec-Fetch-Site` header is `same-site` or `cross-site` is `403 FORBIDDEN` "Access denied", `POST /login` and `POST /logout` included. `same-origin`, `none` or no header passes, so the SPA (also behind the Vite proxy), curl, k6 and the actuator are unaffected. The filter runs before the logout, the login and the rate limiter, so a refused request ends no session, signs no one in and takes no token. Browsers send `Sec-Fetch-Site` only over HTTPS or to localhost, and older ones not at all: a request without it still relies on `SameSite` alone.
- The Kubernetes ConfigMap names the session cookie `__Host-SESSION` (`SESSION_COOKIE_NAME`; locally it is `SESSION`). A browser takes a cookie with that prefix only from this host itself, `Secure`, with `Path=/` and no `Domain`. Another host of the same site can otherwise toss a cookie in: a `SESSION` cookie it sets for the parent domain, with a longer path, reaches this host first, and Spring Session takes the first id that names a session, so the victim would act in the attacker's session on those paths. The server reads the session only from the prefixed name. Browsers drop a prefixed cookie that is not `Secure`, so plain HTTP keeps `SESSION`, and the application refuses to start with a `__Host-` or `__Secure-` name its other cookie settings break (`SessionCookieCheck`). Tests: `SessionCookieCheckTests`, and on a real server `SessionCookiePrefixTests` (the cookie's attributes, a `SESSION` cookie with the same id is no session, logout clears both names).
- Customer accounts track status, failed login count, lockout time, last login, and audit timestamps.
- Five failed logins in a row lock the account for 15 minutes, and a successful login resets the count. A locked or disabled account's login answers `401` "Invalid email or password" like a wrong password, and only after the update a wrong password makes (`CustomerRepository.recordFailedLoginAttempt`): it counts the attempt unless a lock is running, and leaves a running lock as it is, neither its count nor its end changing. So when the database is too busy for that update, a locked or disabled account gets the same `503` as every other login, not a `401` at once that would tell it apart ([docs/operations.md](operations.md) section 1). The same holds while password hashing is busy (below): Spring Security 7 checks the password of an account it is about to refuse as well and swallows only an `AuthenticationException` from that check, so a locked or disabled account gets the `503` of every other login, with a right or a wrong password, and its row stays as it was.
- Login lookup is case-insensitive; on PostgreSQL, indexes on `LOWER(email)` serve it (V16). A username that still holds U+0000 once the form login has trimmed it is an unknown account (`401` "Invalid email or password") with no lookup and no failed-attempt update: no account can hold it, and PostgreSQL would refuse it in text (SQL state 22021) and fail the login with a `500`. A NUL at either end is trimmed off, so that attempt counts for the account it names.
- Passwords are hashed and checked on platform threads of their own, not on the request's virtual thread, whose carrier a BCrypt check would keep until it ended (`OffCarrierPasswordEncoder`; [docs/operations.md](operations.md) section 16, "Request threads: virtual threads"). The threads (`password-hash-N`) are as many as the JVM sees CPUs unless `PASSWORD_HASH_THREADS` caps them, and 32 more passwords per CPU wait for one, so 33 per CPU are taken at a time by default. One more is refused at once (`PasswordHashingBusyException`): `POST /login` (`AppConfig`), `POST /signup`, `POST /admin/merchants` and `POST /admin/riders` (`ApiExceptionHandler`) answer `503 SERVICE_UNAVAILABLE` with `Retry-After: 1` and log a WARN line that starts "Password hashing busy, answered 503". The password was not judged and nothing was written: a signup creates no account, and a login gets no session and counts no failed attempt, for a known and an unknown email alike (Spring Security checks a dummy password for an unknown one) and for the first login after a start. A signup hashes before its transaction begins and a login's check runs in none, so neither holds a database connection while it waits for a thread; only a new staff login is hashed inside the admin's provisioning transaction. Tests: `OffCarrierPasswordEncoderTests`, `PasswordHashingIntegrationTests`.
- Every write endpoint of the API controllers has a token bucket (`POST /logout` and the dev-only H2 console have none) in `RateLimitingFilter` (Redis): login and signup per remote IP, the rest per login (per IP when the request is anonymous, before its `401`). Each bucket refills fully in a minute; a refused request answers `429 RATE_LIMITED` before its handler runs, with `Retry-After` in seconds, and counts in `onlineorder_security_rate_limit_rejected_total{route}`. `Retry-After` is the time one request's tokens take to come back, ceil(cost x refill period / refill tokens) in whole seconds and at least 1, so with every request costing one token it is the refill interval of the table below (1 for `cart`, 3 for `cart-checkout`, 6 for `login`, 12 for `signup`). It is an upper bound: the refusal takes no token, and the bucket may already hold part of one. The UI tells the user to try again in that many seconds. A replay with the same `Idempotency-Key` takes a token like any request. The ids of these routes are decimal digits only (`{id:\d+}` in the mapping), so another spelling of the same number (`+42`, `0x2A`) is `404` instead of reaching the handler past the limit. `RateLimitedRouteMappingTests` checks both for every controller mapping.
- The remote IP of those buckets is the address Tomcat reports. With `SERVER_REQUEST_HEADER_FORWARDED_STRATEGY=web-server` (the Kubernetes ConfigMap sets it; unset, Spring Boot picks it only on a platform it detects, such as Kubernetes), Tomcat's `RemoteIpValve` takes it from `X-Forwarded-For`, but only from a peer with a private, loopback, link-local or carrier-grade NAT address (`server.tomcat.remoteip.internal-proxies`), and it takes the rightmost entry outside those ranges as it is, unchecked. Behind ingress-nginx, which by default replaces the header with the address it sees, a client cannot pick its bucket. Any pod in the cluster can, since the NetworkPolicy opens the application port to all of them and the valve believes what such a peer sends. A proxy with a public address is not believed unless `server.tomcat.remoteip.trusted-proxies` lists it, so all its clients share its bucket, as do all clients of a container run behind a proxy without the strategy; an Ingress that sees node addresses (`externalTrafficPolicy: Cluster`) gives each node one bucket; and an IPv6 client gets one bucket per address, of which it may hold many. Redis keys such as `onlineorder:rate-limit:login:ip:10.0.3.7` (a proxy's private address), or many users refused at once on the overview's "Rate-limit rejections and store failures" panel, show such a shared bucket. The per-account login lock counts failures per login and does not depend on the address.

  | Bucket | Requests | Capacity, refill |
  | --- | --- | --- |
  | `login` (IP) | `POST /login` | 10, one every 6 s |
  | `signup` (IP) | `POST /signup` | 5, one every 12 s |
  | `cart` | `POST /cart`, `DELETE /cart`, `PUT` and `DELETE /cart/items/{id}` | 60, one every second |
  | `cart-checkout` | `POST /cart/checkout` (admin) | 20, one every 3 s |
  | `payment-checkout` | `POST /payments/checkout` | 10, one every 6 s |
  | `order-cancel` | `POST /orders/{id}/cancel` | 20, one every 3 s |
  | `customer-after-sales` | `POST /orders/{id}/after-sales`, `POST /after-sales/cases/{id}/accept-offer`, `decline-offer`, `escalate`, `withdraw` | 20, one every 3 s |
  | `merchant-orders` | `POST /merchant/orders/{id}/accept`, `reject`, `preparing` | 60, one every second |
  | `merchant-after-sales` | `POST /merchant/after-sales/{id}/approve`, `reject`, `offer` | 30, one every 2 s |
  | `rider-deliveries` | `POST /rider/deliveries/{id}/picked-up`, `delivered` | 30, one every 2 s |
  | `rider-availability` | `PUT /rider/me/availability` | 10, one every 6 s |
  | `order-status` | `PATCH /orders/{id}/status` (admin) | 30, one every 2 s |
  | `admin-deliveries` | `POST /admin/deliveries/{id}/picked-up`, `delivered`, `reassign` | 60, one every second |
  | `admin-catalog` | `PATCH /admin/menu-items/{id}`, `PATCH /admin/restaurants/{id}`, `PUT` and `DELETE /admin/menu-items/{id}/stock` | 30, one every 2 s |
  | `admin-provisioning` | `POST /admin/merchants`, `POST /admin/riders` | 10, one every 6 s |
  | `admin-staff-status` | `PATCH /admin/merchants/{id}`, `PATCH /admin/riders/{id}` | 30, one every 2 s |
  | `after-sales-arbitrate` | `POST /admin/after-sales/{id}/arbitrate` | 10, one every 6 s |
  | `refund-retry` | `POST /admin/refunds/{id}/retry` | 10, one every 6 s |
  | `outbox-retry`, `outbox-abandon` | `POST /admin/outbox/events/{id}/retry`, `abandon` (one bucket each) | 10, one every 6 s |
  | `dead-letter-replay` | `POST /dead-letters/{id}/replay` | 10, one every 6 s |
- Roles: `ROLE_USER` (customers), `ROLE_ADMIN` (`/admin/**`, including an `/admin` route without a rule of its own in `AppConfig`; a route outside `/admin` without one needs only a login), `ROLE_MERCHANT` (`/merchant/**`, own restaurant only) and `ROLE_RIDER` (`/rider/**`, own deliveries only). Merchant and rider requests re-check the account's active flag, so a deactivation applies to existing sessions on their next request. Spring Boot's error page is open to the error dispatch of every request (`AppConfig`'s first rule), so an error Spring MVC answers through it reaches an anonymous caller with its own status (`415`, `406`, `500`) instead of `401`; a request for `/error` itself still needs a login (`AnonymousSessionStoreTests`).
- Redis rate-limit store failures fail open and emit metrics instead of blocking core flows: when the bucket check fails (Redis down, unreachable, slower than `REDIS_TIMEOUT`, or refusing the script), the request goes through unchecked, logs a WARN and counts in `onlineorder_security_rate_limit_store_failure_total{route}`. Only the requests whose check failed go unlimited; when every check fails (Redis down for all instances) no bucket refuses anything, login and signup included. Failures seen in 8 of the last 20 half-minutes raise `OnlineOrderRateLimiterFailingOpen`: about 4 minutes into an outage, or within about 8 minutes when sparse traffic keeps failing (one rate-limited request every 3 minutes); a blip of up to about a minute and a half does not, and it resolves about 8.5 minutes after the last failure (runbook in [docs/operations.md](operations.md) section 2).
- Every JSON document the application's `ObjectMapper` reads is limited to 1 MiB, the Ingress's `proxy-body-size` (`spring.jackson.factory.constraints.read.max-document-length: 1048576`), counted in bytes for byte input such as a request body or a Redis message and in characters for JSON held as a `String`, such as a Kafka record: reading a longer one fails, where Jackson's own defaults set no document limit and read a single string of up to 100,000,000 characters before validation looks at it. A request body over the limit answers `400 BAD_REQUEST` "Malformed or missing request body" ([docs/api.md](api.md)); through the Ingress, nginx refuses it first with `413`. The same mapper reads the Kafka records (`EventContracts.read`; Kafka's producer refuses a record over 1 MiB by default) and the dead-letter copies of them, the merchant module's copies of order and case lines (each smaller than the event it came from), the audit details (written by this code from bounded fields) and the push signals over Redis. `EventContracts.serialize` reads back every event it writes as a `String`, so an event over 1,048,576 characters fails in its producing transaction; one with fewer characters but over 1 MiB of UTF-8 (non-ASCII text) still reaches the producer, which refuses it. The catalog cache and its invalidation messages use their own mapper (`TwoLevelCaches.objectMapper()`), which has no document limit. Signup and staff names take at most 100 characters and no ASCII control character (`[^\p{Cntrl}]*`: U+0000 to U+001F and U+007F, while U+0080 to U+009F pass; PostgreSQL refuses U+0000 in text with SQL state 22021, which H2 stores). Free-text fields have no such rule. On PostgreSQL a U+0000 in one stored in a column of its own (an after-sales description or note, a reject reason, a rider's phone) fails its write, which rolls back; `ApiExceptionHandler` answers the `DataIntegrityViolationException` with SQL state 22021 in its cause chain with `400 BAD_REQUEST` "Text must not contain the NUL character" ([docs/api.md](api.md)) and rethrows every other integrity violation unchanged. A field the server trims (`String.trim`) drops a NUL at either end first, as it drops a space. Two fields take a U+0000 on PostgreSQL too: the outbox abandon reason, which goes only into the audit entry's `details`, where Jackson writes the NUL as the escape `\u0000`, and the cardholder name, which is never stored.
