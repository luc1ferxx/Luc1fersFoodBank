# Measuring the ordering path

These local experiments use simulated payments. Each answers a different question. SQL counts measure the early
inventory check, bytes measure two response bodies, and payment-to-inbox time measures an asynchronous database
write. None of them measures the time until a merchant sees a browser notification.

## Delivery list and merchant queue

In a PostgreSQL 16 Testcontainer, `DeliveryPagePostgresTests` measures the change in SELECT calls through
`pg_stat_statements` around the service method. The same fixture and query counter were run on
`8028b40` and on the current implementation, with the expected counts set to each implementation.

| Admin delivery page | Before | Batched rider lookup |
| --- | ---: | ---: |
| Empty | 1 | 1 |
| One delivery | 2 | 2 |
| 50 distinct riders | 51 | 2 |
| 100 distinct riders | 101 | 2 |
| 100 deliveries with one rider | 101 | 2 |
| Filter on an order, one result | 2 | 2 |

The service reads one ordered page, looks up the names of the distinct riders, then maps the page in
its original order. Empty pages skip the second query. The table measures round trips for those reads.
It gives no estimate of the change in HTTP latency.

`MerchantQueueQueryPlanTests` populates 30,000 inbox rows and runs the actual PAID queries through
`EXPLAIN (ANALYZE, BUFFERS, TIMING OFF)`. It checks the first result and 51 rows on the first page,
at the boundary between timed and undated rows, and further into the undated rows. All three use
`idx_merchant_orders_accept_queue` without a separate sort, sequential scan or rows removed by filtering.
The waiting count is a separate query over the visible queue. Its cost can grow with that queue.

```sh
(cd backend && ./gradlew test -x buildFrontend -x syncFrontendBuild --no-daemon \
  --tests '*DeliveryPagePostgresTests' --tests '*MerchantQueueQueryPlanTests')
```

## Inventory and catalog probes

Run from `backend/` with Java 21 and Docker. The test filters give the catalog its own fresh demo data. The normal
suite also exercises the small catalog and the inventory query count.

```sh
CATALOG_PROBE=true ./gradlew test --rerun -x buildFrontend -x syncFrontendBuild --no-daemon \
  --tests '*CatalogCacheIntegrationTests.catalogPayloadProbe' \
  --tests '*StockPostgresIntegrationTests.stockPrecheck_shouldUseOneSelectForAnyCartSize'
grep -h 'PROBE ' build/test-results/test/TEST-*IntegrationTests.xml
```

Check that both tests ran. Testcontainers can skip them on machines without Docker.

### How many times does the early check read PostgreSQL?

| Distinct items with limits, all in stock | SELECTs on 8028b40 | SELECTs with the projection |
| ---: | ---: | ---: |
| 1 | 2 | 1 |
| 5 | 6 | 1 |
| 20 | 21 | 1 |

The old code read the limited IDs and then the quantity for each ID. The new query reads just the ID and remaining
quantity of each requested limited item in ID order. The probe measures the change in `pg_stat_statements.calls`
for menu item reads around `StockService.requireInStock` on an isolated PostgreSQL 16. To check the baseline,
use the same probe method, its imports, `stockReads` and the PostgreSQL preload option on the old checkout, and
expect `size + 1` reads. An early failure or an unlimited item changes the old count.

The probe excludes reading prices, creating the order, checking the limits again and taking inventory at commit.
The last step still uses ordered conditional updates. A shortage rolls the transaction back, including earlier takes.
The database can change after a precheck. See [stock correctness](correctness.md#stock) and the PostgreSQL race
tests for the last unit and a shortage on the second item. These read counts alone give no checkout speedup estimate.

### Does reducing SELECTs make checkout faster?

A separate exploratory service-level comparison used the same application with only `StockService.requireInStock`
swapped between the implementation at `8028b40` and the batch query. Each side started its own PostgreSQL 16
container with Kafka, cache, cleanup and publishing off. Eight workers checked out distinct prefilled carts.
All carts in a row shared the same items. An 80-order warm-up preceded five groups of 200 attempts each.
Every order used a fresh key and the current version. All in-stock orders paid and all attempts with the final
item sold out returned the expected `OUT_OF_STOCK` conflict. No other failure occurred.

| Cart contents | Service P95 ms | Service P99 ms | Mean connection use ms | Samples with a lock waiter |
| --- | ---: | ---: | ---: | ---: |
| 20 unlimited | 23.89 → 24.25 | 25.80 → 27.73 | 17.25 → 18.40 | 0/67 → 0/70 |
| 1 limited | 11.80 → 10.86 | 15.18 → 13.59 | 9.03 → 8.81 | 23/34 → 12/35 |
| 5 limited | 38.25 → 38.55 | 57.03 → 57.07 | 21.11 → 21.28 | 82/83 → 83/85 |
| 20 limited | 102.70 → 107.43 | 159.71 → 143.04 | 54.15 → 50.00 | 221/224 → 207/210 |
| 20 limited, last sold out | 11.82 → 3.93 | 12.88 → 5.74 | 8.70 → 2.97 | 0/33 → 0/11 |

Arrows show old → batch. The timer covered `PaymentService.payAndCheckout` through transaction completion.
The mean comes from changes in Hikari's usage timer. A separate connection polled `pg_stat_activity` for
`wait_event_type='Lock'` at roughly 5 ms intervals. These fractions count observations with a waiter, not
the fraction of customers who waited. The two sides have different sample counts because their durations differ.

This was a single pair using a temporary harness. Only the SQL-count probe above is a regression test. A
sold-out final item avoided most of the old checks. For successful orders touching 20 hot rows, nearly every
sample still had a lock waiter and the P95 did not improve. The difference between these cases matters more
than the small changes in the other rows. No service latency is a release threshold here.

### How much does the page fetch before the first menu is shown?

Each column adds two uncompressed JSON bodies. The old path requests `/restaurants/menu` and then requests the
selected menu again. The current path requests `/restaurants` followed by the same `/restaurant/{id}/menu`.
The client asks for identity encoding. Headers, TLS, images, browser work and transfer time are excluded.

| Restaurants | Items | Full list + first menu, bytes | Summaries + first menu, bytes | Reduction | Cold loads, full → summaries |
| ---: | ---: | ---: | ---: | ---: | ---: |
| 3 | 30 | 10,500 | 3,533 | 66.4% | 4 → 2 |
| 100 | 1,000 | 305,205 | 20,789 | 93.2% | 101 → 2 |
| 1,000 | 10,000 | 3,051,108 | 182,791 | 94.0% | 1,001 → 2 |

The selected menu is 3,008 bytes. The larger fixtures copy the first restaurant and its ten dishes, preserving
the original demo rows. Both cache levels are cleared before testing each path. Loads are successful calls to
the database loader on an L2 miss (`cache.load`, `level=l2`, `result=success`). One loader call can contain
multiple statements. Immediate warm repeats of both paths produced zero further loads. The summaries still grow
linearly with restaurant count. The full endpoint remains available.

## How long after payment does the merchant inbox receive the order?

Run from the repository root with Docker Compose, k6, curl, Python 3.11+ and the JDK 21 tools on PATH. For these
benchmarks the jar can omit the frontend. Use fresh labels each time. The script starts and removes its own
Compose project. Run one at a time, with the catalog bench stopped.

```sh
(cd backend && ./gradlew bootJar -x buildFrontend -x syncFrontendBuild --no-daemon)
export MODE=host JAR=backend/build/libs/OnlineOrder-0.0.1-SNAPSHOT.jar
export CATALOG=summary CART_CONFIRM=versioned WEB_VIRTUAL_THREADS_ENABLED=true
export WARMUP_VUS=50 WARMUP=18 RAMP=20 PLATEAU=45 JFR=true
run=load-tests/bench/run.sh
for setting in always-0 always-8 once-0; do
  VUS=530 RATE=120 LOGIN=${setting%-*} PASSWORD_HASH_THREADS=${setting#*-} \
    INBOX_P95_MAX_MS=2000 "$run" "fixed-$setting" || exit 1
done
for trial in 1-8 1-0 2-0 2-8 3-8 3-0; do
  VUS=500 RATE='' LOGIN=always PASSWORD_HASH_THREADS=${trial#*-} "$run" "busy-$trial" || exit 1
done
python3 load-tests/bench/summarize.py load-tests/bench/runs/fixed-* load-tests/bench/runs/busy-*
python3 load-tests/bench/accept.py load-tests/bench/runs/fixed-always-0 2000
```

The fixed-rate runs start 120 iterations/s for 65 seconds, with at most 530 simultaneous users. Actual starts
can differ by one at the boundary. A closed loop ramps to 500 users over 20 seconds and holds for 45 seconds.
It lets a slower login reduce the rate of subsequent orders. Each iteration lists restaurants, chooses a menu,
adds one to three items, reads the cart version, pays and lists orders. Warm-up users are separate. A run with
`LOGIN=once` still signs in each user on first use and again after an expired session.

`INBOX_P95_MAX_MS` enables an explicit acceptance check. The example's two seconds are a local test budget.
The script polls PostgreSQL for up to about one minute after k6 stops. Both k6 phases must pass their thresholds,
the recording must contain a successful checkout and no dropped arrivals, the paid count must be positive and
equal the inbox count, and P95 must be within budget. Without the variable the runner retains measurements even
when k6 exits 99. Run `accept.py` separately to assess such a run. A passed k6 threshold allows some HTTP failures.
Read the error column as well. Keep raw JFR, cookie and application logs private in the ignored run directory.

### Local results, 2026-12-12

One machine with 15 JVM-visible CPUs shared by k6, Docker and the application. Java 21, 1 GiB heap, G1, virtual
request threads, 30 database connections and a 30-second merchant acceptance deadline. The BCrypt queue holds
480 tasks throughout. A worker setting of 0 selects 15 threads here. The deployable default is unchanged.
The data for all rows came from the same backend jar with rate limits disabled and demo data.

HTTP rates, P99s, thread samples and the pressure columns below use the last 35 seconds of each plateau.
“Inbox” uses **every** measured payment, including the lead-in and drain. It is the P95 of
`merchant_orders.created_at - order_payments.captured_at` for the same order. “Paid” counts actual captures.
The checkout rate counts HTTP 200s from the payment endpoint only. Arrival rate counts whole iterations.

| 120 starts/s | Workers | Paid = received | Checkouts/s | Login P99 ms | Checkout P99 ms | Inbox P95 ms | JVM cores | Hash share |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Login every time | 15 | 7,800 | 119.3 | 187.2 | 71.4 | 572.447 | 8.5 | 84.7% |
| Login every time | 8 | 7,801 | 119.7 | 117.3 | 62.8 | 544.655 | 8.6 | 85.1% |
| Reuse session | 15 | 7,801 | 119.9 | — | 23.1 | 518.745 | 1.4 | — |

All three passed the two-second budget. No HTTP failures, dropped starts or pool timeouts were recorded.
The reused-session window contained no login. At the default worker count the run paid roughly the same
number of orders per second with 1.4 JVM cores instead of 8.5. These are single observations at this load.
The small inbox difference between 8 and 15 workers does not establish a reliable advantage.

Kafka lag is the highest finite `records_lag_max` reported by any sampled client or partition. Outbox age
is the oldest observed pending event. Both are sampled roughly once a second, but the application now reads the
outbox age only every 15 s (every scrape read it for the rows here), so a new run's maximum comes from a few readings
and is not comparable with these rows. The P99 for acquiring a connection
is the upper bound of a Hikari histogram bucket. “Hash share” is the sum of JFR `jdk.ThreadCPULoad` user and
system values on `password-hash-*` threads divided by the sum across all reported threads in that time window.
The summary also separates merchant inbox, scheduler and deadline poller threads. A missing value is shown as
a dash. The percentages describe CPU samples in the JVM. They do not measure scheduling delay or host utilization.

### Closed loop, 500 users and a fresh login per iteration

The three pairs alternated the order of the two caps. The rows appear in execution order. The JVM,
the queue capacity and all other workload settings stayed fixed. Each run used a fresh stack.

| Pair | Workers | Paid = received | Checkouts/s | Login P99 ms | Checkout P99 ms | Inbox P95 s | Peak DB waiters | Acquire P99 ms | Peak consumer lag | Outbox age s | Hash share |
| ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| 1 | 8 | 7,743 | 125.5 | 1671.8 | 60.9 | 0.552 | 1 | 5.6 | 0 | 0.6 | 86.0% |
| 1 | 15 | 9,676 | 167.6 | 549.2 | 235.4 | 20.134 | 134 | 179.0 | 410 | 0.8 | 88.0% |
| 2 | 15 | 9,577 | 163.9 | 627.6 | 288.8 | 21.116 | 137 | 223.7 | 271 | 1.4 | 87.9% |
| 2 | 8 | 7,746 | 126.1 | 1604.2 | 61.8 | 0.539 | 22 | 4.2 | 0 | 0.5 | 85.3% |
| 3 | 8 | 7,752 | 125.6 | 1672.9 | 66.9 | 0.549 | 19 | 7.0 | 0 | 0.6 | 85.7% |
| 3 | 15 | 9,682 | 166.4 | 526.1 | 260.7 | 20.085 | 102 | 179.0 | 408 | 0.8 | 87.8% |

All six runs passed the k6 thresholds. No HTTP failures, dropped iterations or Hikari timeouts were recorded.
Every paid order reached the inbox. The independent two-second check rejected **all three default-cap runs**
and passed the other three. The latency budget caught an issue that checking response status alone missed.

The following comparison uses the median of each metric across three runs per setting.

- Payment-to-inbox P95 fell from 20.134 s to 0.549 s. Checkout P99 fell from 260.7 ms to 61.8 ms.
- Login P99 rose from 549.2 ms to 1,671.8 ms. Checkouts fell from 166.4/s to 125.6/s, a 24.5% drop.
- Peak clients waiting for a connection fell from 134 to 19. Peak consumer lag fell from 408 to 0.
  The median sampled peak age of a pending outbox entry was 0.8 s and 0.6 s respectively.

These observations are consistent with pressure on the consumers and the shared database pool. The smaller
pool of hash workers slows logins and admits fewer checkouts into the downstream pipeline. It also changes
CPU competition. The experiment cannot isolate how much of the improvement came from each effect. The
fixed-rate comparison above stayed within budget at both settings. The older tests in
[operations §16](operations.md#16-threads-and-the-database-pool) also changed other code and used a different
request mix. Their numbers are separate observations.

Keep the automatic worker count as the default. Evaluate a smaller cap against both the login and inbox
budgets on the target CPU quota, arrival rate and session mix. An 8-thread cap has no effect on a JVM that
sees two CPUs. For this experiment the two-second budget is deliberately stricter than the overloaded
default configuration achieves.

## Adaptive admission with guarded edits, 2026-12-12

This separate comparison used a fresh isolated stack each time and the same backend-only JAR in both runs
(SHA-256 `334fa4d5729459081bde258955df773ce57c29b47a649943eb8dc58966359393`). The subsequent change
to avoid duplicate auditing of a mismatched dead-letter header is outside this workload.
The host JVM saw 15 CPUs and used a 1 GiB heap and a 30-connection primary pool. The 500 virtual users
each logged in every iteration. `CART_CONFIRM=guarded` reads the cart before each addition and once
before payment, sends its ID and version on writes and assigns distinct idempotency keys. This adds work
compared with the earlier version-only benchmark. Both runs had the demo seed, virtual threads, JFR,
a 30-second acceptance timeout and the Redis request quotas disabled.

| Admission | Paid / received | Successful checkouts/s | Login P99 ms | Checkout P99 ms | Inbox P95 s | DB waiters peak | Consumer lag peak | Overdue sample peak | 2 s check |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| Off | 9,130 / 9,130 | 157.5 | 571.6 | 252.0 | 22.246578 | 141 | 317 | 1,653 | Failed |
| On | 8,296 / 8,296 | 134.2 | 1,321.3 | 99.8 | 0.657675 | 51 | 0 | 0 | Passed |

Both k6 runs passed, with no HTTP failures, dropped iterations or Hikari timeouts. The receipt check
in `accept.py` correctly failed the off run even though all payments eventually arrived. Only orders of
the measured users count toward receipt latency. PostgreSQL measures from payment capture to the visible
merchant row's creation for the full run, including ramp. The benchmark waits up to 60 seconds for the
inbox to catch up. Requests per second and HTTP percentiles use the final 35 seconds of the plateau.
The overdue count samples the whole database every 30 seconds, including any outstanding warm-up orders.
A zero sample can miss a short backlog. The overdue sample peak was measured with the monitor's earlier 2 s cutoff
(60 s since), so it also counted late receipts.

Enabling the controller reduced the observed checkout P99 and brought inbox P95 within budget. The price was
14.8% fewer successful checkouts per second and a higher login P99. The hash worker target fell from 15
through 12 to 9, and the checkout limit fell from 22 to 14. The controller refused no checkouts.
That build restored the checkout limit only together with a hash worker, after five samples with CPU below 55% and
no queued hash. With up to 161 logins waiting for a hash and CPU mostly between 55% and 70%, that never happened:
the limit stayed at 14 to the end. The current controller restores the checkout limit after five calm samples,
whatever the hash queue ([operations §17](operations.md#17-merchant-receipts-and-admission)). Replayed on this run's
samples, which ignores its effect on the run, that rule brings the limit back to 22 within about 30 seconds of the
cut. [The rerun below](#rerun-with-and-without-the-checkout-gate-2026-12-17) measured the current controller.
JFR attributed 86.9% and 86.0% of reported thread CPU samples to hashing respectively. One pair, off first,
cannot isolate either control's effect, predict performance at a fixed arrival rate or establish production
capacity. Keep admission opt-in. See [operations §17](operations.md#17-merchant-receipts-and-admission).

```sh
(cd backend && ./gradlew bootJar -x buildFrontend -x syncFrontendBuild --no-daemon)
export MODE=host JAR=backend/build/libs/OnlineOrder-0.0.1-SNAPSHOT.jar
export CATALOG=summary CART_CONFIRM=guarded LOGIN=always PASSWORD_HASH_THREADS=0
export WARMUP=18 WARMUP_VUS=50 RAMP=20 PLATEAU=45 JFR=true VUS=500 RATE=''
for gate in false true; do
  ADMISSION_ENABLED=$gate load-tests/bench/run.sh "guarded-$gate" || exit 1
done
python3 -B load-tests/bench/summarize.py load-tests/bench/runs/guarded-*
python3 -B load-tests/bench/accept.py load-tests/bench/runs/guarded-false 2000
python3 -B load-tests/bench/accept.py load-tests/bench/runs/guarded-true 2000
```

Use new labels for repeat runs. Passing `INBOX_P95_MAX_MS=2000` to `run.sh` enforces the same acceptance
check at the end of each run. The example measures both settings before applying the check.

### Rerun with and without the checkout gate, 2026-12-17

The same workload ran three times per setting, in mixed order, on commit `3884d25` (backend-only JAR, SHA-256
prefix `179d43347b9fc1cf`). The third setting is a build of that commit without the `addInterceptor` line of
`AdaptiveAdmission` (`816ab03082a0d6c9`), so the checkout gate is never asked and the hash-worker control runs
alone. Each cell is the median of three runs with their range.

| Admission | Successful checkouts/s | Login P99 ms | Checkout P99 ms | Inbox P95 s | DB waiters peak | Consumer lag peak | 2 s check |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| Off | 158.1 [156.9–160.1] | 542 [492–574] | 253 [242–254] | 19.97 [18.89–20.90] | 155 [153–179] | 227 [125–533] | Failed 3 of 3 |
| On | 133.3 [127.5–136.5] | 1,621 [1,322–1,644] | 93 [66–96] | 0.587 [0.558–0.610] | 36 [15–38] | 0 | Passed 3 of 3 |
| On, no checkout gate | 129.1 [127.8–130.4] | 1,689 [1,611–1,697] | 89 [87–90] | 0.599 [0.592–0.600] | 21 [8–30] | 0 | Passed 3 of 3 |

All nine k6 runs passed without HTTP failures, dropped iterations, refusals or Hikari timeouts, and every paid order
reached the inbox. The controller cut the hash workers from 15 to 8 or 9 and the checkout limit from 22 to 14, then
raised the limit in steps of two until the next cut. No sample had a request waiting at the gate, and the build
without it measured the same within the spread of the runs. So in this workload the whole effect of admission, on
the inbox and on logins, is the hash workers': the gate was never the limit.

### Sustained overload of one pod, with and without the gate, 2026-12-17

To load the gate itself, the same two builds ran as one container with a pod's shape (`MODE=pod`: 2 CPUs, 1 GiB
and an 18-connection pool, so 13 checkout slots, 8 under pressure) under 600 users who keep their sessions
(`LOGIN=once`), with the 250 ms default wait. Three runs per setting, in pairs that alternated which setting ran
first. The plateau lasted 60 seconds after a 60-second ramp: the rate, P99, waiter and lag columns cover its last
50 seconds (Checkout P99 counts the refused answers too), Inbox P95 every paid order of the run, ramp included.

| Admission | Successful checkouts/s | Refused checkouts/s | Checkout P99 ms | Inbox P95 s | DB waiters peak | Consumer lag peak |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| On | 161.7 [154.3–173.0] | 46.9 [44.4–56.8] | 404 [398–444] | 0.889 [0.800–0.889] | 162 [152–182] | 0 |
| On, no checkout gate | 213.3 [213.3–213.7] | 0 | 316 [313–323] | 15.31 [13.99–15.69] | 186 [181–198] | 597 [507–633] |

The pod used both CPUs throughout the plateau. Without the gate it took payments a third faster than it delivered
them: it paid about 213 orders a second, and the merchant inbox received about 163 a second, the same as with the
gate (154 to 174). So the 50 extra orders a second only lengthened the backlog. The receipt delay rose by about
0.23 s for every second of the plateau, from 2 s to 4 s at its start to 16 s to 18 s at its end, and was still
rising when the load stopped with about 3,200 to 3,400 paid orders waiting (all of them arrived afterwards). The
15 s in the table therefore reflects the length of the run, not a level the pod settles at. With the gate the pod
paid what it could deliver: it refused 20% to 27% of the window's checkouts (17% to 20% of a whole run's, 3,254 to
3,912), each answered `503` after about 0.28 s, and its slowest receipt took 1.70 s.

`accept.py` fails all six runs, the gated ones because k6's `checkout_success_rate` threshold (95%) was crossed,
the others on the inbox. In both settings the hash workers sat at their floor of one, so the sign-ins of the ramp
queued (login P99 about 11 s) and 265 to 501 of them got the hashing `503`. A refused checkout leaves its cart
behind, so the script's next add often met `409 CART_RESTAURANT_CONFLICT` and replaced the cart (2,129 to 2,607
times a run).

So on a saturated pod the gate is what sheds checkouts: about one refused in five keeps payments at the rate the
consumers deliver, and the receipts within two seconds. A deployment that would rather take every payment leaves
admission off and, going by the build without the gate, accepts a receipt delay that grows for as long as the
overload lasts. What the gate does to a short burst, which ends before the consumers fall behind, is in
[the burst comparison](resilience.md#the-same-burst-without-the-gate-2026-12-17). These are three runs per setting
on one laptop that also ran the load generator; only the 250 ms wait was run under this load, and admission off was
not run on the pod.

```sh
(cd backend && ./gradlew bootJar -x buildFrontend -x syncFrontendBuild --no-daemon)
docker build -t onlineorder-bench:gate backend
MODE=pod IMAGE=onlineorder-bench:gate CATALOG=summary CART_CONFIRM=guarded LOGIN=once WARMUP=18 RAMP=60 \
  PLATEAU=60 VUS=600 RATE='' ADMISSION_ENABLED=true load-tests/bench/run.sh pod-gate-1
python3 -B load-tests/bench/summarize.py load-tests/bench/runs/pod-gate-1
```

## Where the CPU time goes, 2026-12-22

The runs above that sign in every time spend most of their CPU on password hashing. This one shows the rest: a JFR
recording of the application under the order flow with sessions kept (`LOGIN=once`), 250 iterations started per second,
1,743 HTTP requests per second. The JVM used 2.6 of the host's 15 cores with a 1 GiB heap. Merchants accepted nothing,
so every paid order was cancelled and refunded after 30 s, work of the deadline and after-sales pollers below and of
some of the Kafka listeners. It began 6 s into the measured 50 s: over the last 30 s those pollers took 5.6%, not 4%.

| Threads | Share of the recorded CPU time |
| --- | ---: |
| Requests (the carriers of the virtual threads) | 55% |
| Kafka listeners | 21% |
| Redis client | 8% |
| Pollers that wake virtual threads after network reads | 6% |
| Deadline and after-sales pollers | 4% |
| Everything else: Tomcat's acceptor and poller, JIT compiler, push, scheduler, metrics | 6% |

The shares are user plus system time from `jdk.ThreadCPULoad` over 50 s of the plateau. The event leaves out the
garbage collector and other threads inside the JVM: about 5% of the 2.6 cores is in no row. 37% of the recorded time was
spent in the kernel. A second run, a closed loop of 600 users at 1,906 requests per second, gave 57, 20, 7, 5 and 3%,
and 32% in the kernel. Garbage collection paused the application for 0.44% of the time (48 young collections, the
longest 15 ms, and 3 concurrent cycles, whose longest pause took 30 ms) while it allocated 581 MB/s, 333 KB per request,
64% of it in the request threads. No virtual thread pinned its carrier for 20 ms or longer, the shortest pin the
recording keeps.

The execution samples of the same 50 s, by the library whose code was running (JDK frames count for their caller):

| Library | Share of the samples |
| --- | ---: |
| Spring Data JDBC, Spring JDBC, PostgreSQL driver and pool | 34% |
| Other Spring classes: core, beans, context, utilities | 22% |
| Jackson | 11% |
| Tomcat | 8.5% |
| Metrics and tracing | 4.6% |
| Event schema validation | 4.2% |
| Spring MVC | 4.1% |
| The project's own code | 3.4% |
| The rest: Kafka client, proxies and transactions, logging, security, sessions, cache | 9% |

Sample shares are not CPU shares. JFR samples Java frames only, so the kernel time above is missing from them, and it
took one sample for every 13 ms of user time, unevenly: the Redis client had 6% of the user time and 0.6% of the
samples. One hot spot shows the difference. Spring Data builds the SQL text of `CartRepository.getByCustomerId` again on
every `GET /cart`, which took 4.5% of the samples. A trial with the statement written out in `@Query` saved about 40 µs
of the 720 µs of CPU such a request costs in a run of `GET /cart` alone (four rounds, one of them with the opposite
result), well under 1% of the CPU of the whole flow, so the method stayed as it is.

These are runs with the JVM on macOS with 15 cores, not in a Linux pod with 2 CPUs. `MODE=host JAR=<jar> JFR=true
LOGIN=once RATE=250 VUS=600 RAMP=15 PLATEAU=60 load-tests/bench/run.sh <label>` records the thread times of such a run.
The samples need `'jdk.ExecutionSample#period=1ms'` in the script's `JFR.start` line as well: at the profile's default
of 10 ms, JDK 21 on macOS took only 11 samples a second.
