# Checkout under concurrent load and infrastructure failures

Run the real Spring Boot application on a disposable local network with PostgreSQL 16, Redis and a replica,
three Sentinels, and three Kafka brokers. The runner uses the demo payment and refund providers. It has no
option to point at an existing deployment. It kills containers and temporarily changes a topic's minimum
in-sync replica count **inside its own Compose project**.

## Run from the repository root

Use JDK 21 (including `javac`), Python 3.11+, Docker Compose v2 with `--wait`, and k6. Allow enough memory
for three 1 GiB application containers and the infrastructure. Run one workload at a time. The probe compiles
against the Kafka client inside the executable JAR. Keep that JAR unchanged for the duration of the run.

```sh
(cd backend && ./gradlew bootJar -x buildFrontend -x syncFrontendBuild --no-daemon)
python3 -B load-tests/resilience/run.py first
python3 -B load-tests/resilience/run.py six --partitions 6 --only scale rebalance
python3 -B load-tests/resilience/run.py baseline --only stock --hot-limit 0
python3 -B load-tests/resilience/run.py guarded --only stock --hot-limit 2
python3 -B load-tests/resilience/run.py --help
```

An existing run directory is never overwritten. Use a new label each time. Each run uses a fresh
`foodbank-lab-<random>` project, private data services, demo accounts and random app and management
ports on IPv4 loopback. Each instance has two CPUs, a 1 GiB memory limit and a distinct worker ID.
The database lives on tmpfs. The script removes its own containers and volumes on success, failure and
handled interruption. If the runner itself is killed, inspect the project name and use the recorded
`cleanup_command` from **inside** `load-tests/resilience`. Other Compose projects are outside that command.

Check `load-tests/resilience/runs/<label>/result.json`. Only `passed: true` after `cleaned: true` indicates
success. A partial report includes completed stages. The directory contains the application JAR hash,
per-stage metrics, k6 summaries and logs where applicable. Failures may also leave a local stack log.
Keep these ignored files private. On ARM an experimental native broker can crash at first boot. Only a
broker exit 139 during initial startup gets one retry, recorded as `native_startup_retry`. Fault injections
have no such retry.

## Acceptance criteria

`--only` accepts one or more names below. They run in this order. The full exercise runs them all.

| Stage | What the runner must observe |
| --- | --- |
| `circuit` | The simulated provider fails the first attempt for each refund. One application opens its circuit, a second order pays and cancels while it is open, and the second refund remains pending with zero attempts. Both refunds eventually have matching, distinct credits and the circuit closes. |
| `scale` | One, two and three instances share a fixed primary pool budget (30, 15 or 10 per instance). The default arrival window starts 12 order flows/s for 20 s, up to 60 virtual users with session reuse. Every instance processes payments. No dropped starts or failed checks. The client, application meters, unique orders, captures, merchant receipts and paid notifications agree. The receipt P95 budget defaults to 2,000 ms. |
| [`stock`](stock/README.md) | Two sets of customers start together. Exactly 20 of 80 hot-item buyers pay, the rest see sold out and all 20 ordinary buyers pay. The test reconciles stock reservations, captures, receipts and notifications. Only temporary hot-item refusals permit a bounded same-key retry. |
| [`redis`](redis/README.md) | Kill the Redis primary. Check election, replication marker and writability. Reuse the session on all three apps, wait for Pub/Sub, update the menu and verify fresh reads and a payment before restoring the old primary as a replica. |
| [`kafka`](kafka/README.md) | Kill the leader of order partition 0. Confirm leader change, ISR 3 → 2, a paid order delivered at minISR 2 and a rejected probe at minISR 3. Require a failed publish and an unpublished, paid order without a merchant receipt while writes are blocked. Restore minISR 2, verify the retained order's effects, restart the broker, check ISR 3 and read back the probe records. |
| `rebalance` | Kill an app that owns merchant partitions. Pay on one survivor with the old session, replay on the other, verify ownership transfer and a new commit on a transferred partition. Check business effects and the rejoined group. |
| `quota` | Recreate three instances with Redis quotas enabled. Issue the same checkout through all nodes. Ten rapid requests resolve to one order, the eleventh returns `429 RATE_LIMITED` with a retry hint and a retry after refill returns the original order. |

At the end the merchant consumer group must be stable, fully assigned and caught up. SQL checks for
unpublished events, dead letters and payments missing a merchant receipt must each return zero.

## Interpreting results

- The scale test holds total arrival rate and total database connection budget constant. Each VU sticks
  to one app. This measures latency and distribution on one machine. Capacity needs a separate rate
  sweep. k6 may schedule one extra start at the exact window boundary. Only that planned count has
  tolerance. Every actual completed iteration must match an actual payment.
- The two P99 measurements have different meanings. Scale measures one checkout HTTP request. The
  mixed test includes the buyer's backoff and retries up to a final outcome. Receipt P95 measures
  `merchant_orders.created_at - order_payments.captured_at` from PostgreSQL.
- All stages use checkout admission. `--checkout-wait-ms` selects the pre-controller slot wait
  (default 250, range 0–2000). Even one global rejection fails the mixed workload. Look at
  `stock_admission_rejected_per_node` for these refusals and `stock_busy` for per-item retries.
  Only the quota stage enables the separate Redis rate limits.
  The lab uses longer merchant deadlines to keep orders from being cancelled during a test. Its
  failure injection, two-minute L1 TTL and short circuit cooldown are local settings.
- Each group has three listener threads per app. Idle members are expected when there are more
  consumers than partitions. The lab checks broker offsets and database effects separately.
  A single host cannot demonstrate tolerance to host loss. Redis replication is asynchronous.
  A unique business effect on replay does not establish exactly-once transport.
- CI validates Compose, script syntax and the runner's Python tests. The live drill is separate.
  Run `python3 -B -m unittest discover -s load-tests/resilience` for orchestration tests without Docker.
