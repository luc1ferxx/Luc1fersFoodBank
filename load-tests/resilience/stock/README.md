# Hot-item checkout isolation

When one popular item has a stock limit, otherwise independent checkouts can queue on its
PostgreSQL row. Each queued transaction holds a pooled connection. This exercise sends
two cohorts at the same time and checks that unrelated orders can still pay.

## Admission

Leave `STOCK_HOT_ITEM_IDS` empty to disable this control (the application default). Set it
to a comma-separated list of distinct positive menu item IDs and set
`STOCK_HOT_ITEM_CONCURRENCY` to the maximum admitted transactions per configured item
per JVM (default 2). Small limits trade queueing in the database for client retries.
For example, three instances with a limit of two can admit up to six transactions for
one item across those instances, provided all see the item as limited. This policy has
no distributed lock and does not keep a stock count in memory.

1. Lock the customer's cart, check its identity and resolve any idempotent replay. A
   fresh checkout also checks the cart version.
2. The existing unlocked availability query returns limited items in ascending ID order.
   A known shortage is `409 OUT_OF_STOCK`. Only configured IDs present in this result
   need a permit. Checkouts still need a database connection for this precheck. A
   concurrently added limit can miss admission, so the final conditional updates
   always decide whether an order can commit.
3. Try the permits without waiting, before inserting the order. If one is unavailable,
   release the partial set and return `503 STOCK_BUSY` with `Retry-After: 1`. The
   transaction rolls back the fresh idempotency record too. A client may retry the
   same cart ID, version, payment and key with bounded jitter. A changed cart must
   be reconfirmed.
4. Successful acquisitions last until transaction completion, including rollback.
   Both PAID and PLACED checkouts still finish with `StockService.reserve`. No additional
   query or release runs between the stock take and commit. Cancellations can still
   return inventory without acquiring permits.

The per-item control complements the global checkout limit and Redis quotas. It cannot
reserve connections for ordinary orders. The administration API can change the stock
limit independently. Menu item IDs and stock numbers are absent from metric labels.
The existing checkout failure counter exposes local refusals as
`onlineorder_checkout_requests_total{result="failure",reason="hotitembusyexception"}`.

## Mixed workload

Use the parent lab on a **disposable** stack. The script mutates stock through the
admin API and creates accounts, carts and paid orders. It accepts only explicit
loopback HTTP ports, disables redirects and refuses to replace an existing item
limit. The default hot item is 1 and the ordinary item is 2. Both must start
unlimited. Disable the Redis signup and login quotas in the isolated exercise.
Keep the merchant accept timeout longer than the run so automatic cancellations
cannot replenish stock. No other client should modify either item during the run.

For a manual run from the repository root, set `BASE_URLS` to the comma-separated
loopback app URLs of the same lab (or use `BASE_URL` for one app). Choose a fresh
prefix and summary file for every run.

```sh
BASE_URLS=http://127.0.0.1:18080,http://127.0.0.1:18081 \
  USER_PREFIX=mixed-a STOCK=20 BUYERS=80 NORMAL_BUYERS=20 PREP_MS=15000 \
  k6 run --no-usage-report --summary-export=/tmp/mixed-a.json load-tests/resilience/stock/mixed.js
```

The integer settings `ITEM_ID` and `NORMAL_ITEM_ID` select different demo items.
The buyer emails start with `USER_PREFIX-hot-` and `USER_PREFIX-normal-`. Each
cohort rotates through the instances. Every buyer signs in before the common start,
adds one unit using the cart ID, version and an edit key, checks the resulting
cart from the primary, and submits the payment with its own stable key and snapshot.

* Exactly `STOCK` hot orders must pay. The remaining hot buyers must receive
  `409 OUT_OF_STOCK`. All ordinary orders must pay. The final admin read must
  show zero remaining before teardown removes the limit.
* Only a hot checkout that gets `503 STOCK_BUSY` with `Retry-After: 1` is retried,
  at most `MAX_BUSY_RETRIES` times (default 12), each after 1–1.3 seconds.
  Other errors, ordinary order refusals, exhausted retries or late preparation
  fail the run. Increase `PREP_MS` for larger cohorts, but keep it below
  Tomcat's 75-second keep-alive: some buyers who idle for longer get
  `connection reset by peer` on the checkout
  ([measured](../../../docs/resilience.md#the-same-burst-without-the-gate-2026-12-17)).
* `stock_busy` counts deferred attempts, including repeat deferrals.
  `stock_checkout_duration` and `normal_checkout_duration` measure milliseconds
  from the first checkout attempt through the final answer, including backoff.
  Optional `NORMAL_P99_MS` enforces an ordinary P99 budget. A short run with a
  handful of ordinary buyers is a correctness check and gives a noisy P99.
* Compare fresh stacks with the same CPU and connection budgets, warmed routes,
  traffic and Kafka settings, once with the IDs empty and once with item 1 enabled.
  Inspect both cohorts and the Kafka-fed merchant inbox before inferring a benefit.
  A killed run can skip teardown. Remove the private lab through its owner.

## Focused tests

```sh
(cd backend && ./gradlew test -x buildFrontend -x syncFrontendBuild --no-daemon \
  --tests '*HotItemAdmissionTests' --tests '*Stock*Tests')
```

`StockPostgresIntegrationTests` queues one purchase behind a held inventory row,
checks rejection and rollback of a second purchase, verifies an unrelated purchase
and a replay can finish, then retries the same key after the row is released.
The unit tests cover partial acquisitions and invalid configuration. Run with
Docker available and confirm no PostgreSQL tests were skipped.
