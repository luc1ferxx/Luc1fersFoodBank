# Checkout and recovery measurements

Local Docker runs on December 12, 2026, except where a section gives another date. See the [runner and acceptance criteria](../load-tests/resilience/README.md).
Payments and gateway faults are simulated. PostgreSQL, Kafka, Redis, network calls, process termination,
application instances and HTTP clients are real. All containers share one machine.

## Fixed total connection budget

```sh
(cd backend && ./gradlew bootJar -x buildFrontend -x syncFrontendBuild --no-daemon)
python3 -B load-tests/resilience/run.py primary
```

One run at each size. The application had 2 CPUs and 1 GiB per instance. The database had 30 application
connections across all instances. Each application had three merchant consumer threads. Kafka had three
partitions, three brokers and three replicas. k6 started 12 order flows per second for 20 seconds with
60 virtual users, each reusing its session. The load generator distributed users directly across instances.
The checkout admission control was enabled. Redis quotas were disabled during load generation.

| Instances | Connections per instance | Captures per instance | Checkout HTTP P99 | Capture to merchant receipt P95 |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 30 | 240 | 23.81 ms | 500.06 ms |
| 2 | 15 | 118 + 123 | 38.99 ms | 333.36 ms |
| 3 | 10 | 82 + 79 + 79 | 62.04 ms | 372.23 ms |

The second window included one extra start on its closing boundary. Across all three windows there
were 721 paid orders. Each had a distinct order number, capture, merchant receipt and paid notification.
There were no dropped starts. The measured P95 stayed below the two-second receipt budget at each size.
Checkout P99 increased with instance count in this sample. The extra consumers could not process more
than three partitions at once. This workload leaves peak throughput and the cause of the P99 change open.

## Faults observed with the three-partition configuration

| Exercise | Observation |
| --- | --- |
| Mixed stock | 80 buyers contested 20 portions. Exactly 20 paid and 60 saw sold out. All 20 buyers of the other item paid. There were 52 temporary busy responses. End-to-end P99 including retry waits was 1,412.78 ms for the hot item and 124.43 ms for ordinary orders. |
| Redis | The primary was killed. Promotion and the marker check took 4.687 s. The previous session worked across the three instances. After a menu edit, all three served fresh values within the 18 ms observation, with one successful menu load per instance. The old primary rejoined as a replica in 1.925 s. |
| Kafka | The leader of partition 0 changed from broker 3 to 1. The probe observed that change after 8.555 s. With two in-sync replicas a payment reached the inbox. Requiring three temporarily kept another paid order in the outbox. The receipt check passed 0.572 s after restoring the minimum to two. The restarted broker restored the ISR to three in 2.316 s. |
| Quota | Ten rapid same-key submissions across three applications returned one order. The next was refused with HTTP 429. After the six-second retry hint the same key still returned the original order. |
| Refund isolation | The simulated provider failed the first submission for each refund. The circuit blocked 16 polls. A second order paid and cancelled while it was open. The second refund was pending with zero attempts. Both distinct credits matched the ledger after 16.341 s from the first observed opening. |

The last merchant group sample showed 776 committed offsets summed across the three partitions, log end
776 and lag zero. SQL found no unpublished events, dead letters or payments missing receipts. Offset totals
include events outside the scale windows. Timings include the probes and polling intervals. These observations
are specific to this local workload. The backend-only JAR SHA-256 began with `fdfdf4ffd3db1568`.

## Proving partition takeover with six partitions

```sh
(cd frontend && npm ci)
(cd backend && ./gradlew bootJar --no-daemon)
python3 -B load-tests/resilience/run.py transfer --partitions 6 --only redis kafka rebalance quota
```

In a separate run with six partitions the Kafka Admin probe resolved group members to live Compose
services before choosing a victim. Instance 2 owned partitions 0 and 4. Both were empty. After its
process was killed, the first survivor accepted six checkouts with the previous session and the
other survivor replayed their payment keys. An intermediate snapshot saw one outstanding event on
each of the two affected partitions. The surviving members took over in 47.246 s including polling
and business checks. Both affected partitions had a new commit, as shown below.

| Partition | Owner before | End before | End while waiting | New owner | Committed offset after takeover |
| ---: | --- | ---: | ---: | --- | ---: |
| 0 | app2 | 0 | 1 | app3 | 1 |
| 4 | app2 | 0 | 1 | app3 | 1 |

Membership went from nine to six and back to nine. The six orders each had one capture, one merchant
receipt, one paid notification and one published payment event. After rejoin, a new checkout replayed
on the returning instance. At the end of the run all six partitions were assigned, lag was zero and the
final database checks passed. This includes a second broker failure exercise where the delayed payment
reached the merchant check 82 ms after the replication requirement was restored. That interval excludes
the outage. JAR SHA-256 prefix `f2aef70233dc63c7`.

## Takeover with a 15 s consumer session timeout, 2026-12-19

```sh
(cd backend && ./gradlew bootJar -x buildFrontend -x syncFrontendBuild --no-daemon)
python3 -B load-tests/resilience/run.py <label> --partitions 6 --only kafka rebalance
python3 -B load-tests/resilience/run.py <other-label> --partitions 3 --only kafka rebalance
```

The takeovers above waited for the Kafka client's default session timeout of 45 s: a killed instance sends no
more heartbeats, and the broker hands its partitions to the other members only once its session has expired. The
consumers now use 15 s (`KAFKA_CONSUMER_SESSION_TIMEOUT_MS`, [docs/operations.md](operations.md) section 4,
"Environment", which also lists what it costs). The same exercise, one run each, measured from the kill to the
last check as above:

| Partitions | Session timeout | Takeover |
| ---: | ---: | ---: |
| 6 | 45 s (2026-12-12) | 47.246 s |
| 6 | 15 s | 15.052 s |
| 3 | 45 s (2026-12-12) | 46.358 s |
| 3 | 15 s | 15.243 s |

A takeover still waits for the session to expire, 12-15 s after the kill, since the last heartbeat (every 3 s)
came before it. Both runs also passed the broker failure exercise, whose leader change the probe observed after
9.907 s and 13.929 s, and ended with the merchant group fully assigned, lag zero and no unpublished event, dead
letter or missing receipt. JAR SHA-256 prefix `34ae162c4cfeb37c`.

## Finding the admission limit

The same three application instances share 30 database connections. Every instance admits at most
seven checkouts at a time before adaptive reductions. A separate cap allows two transactions at a time
on the limited item per JVM. The first gate waits before the controller. The second gate operates
inside the transaction and refuses immediately when busy. PostgreSQL remains the stock authority.

```sh
python3 -B load-tests/resilience/run.py short --partitions 6 --only circuit stock \
  --buyers 400 --stock 100 --normal 60 --prep-ms 35000 --checkout-wait-ms 250
python3 -B load-tests/resilience/run.py longer --partitions 6 --only circuit stock \
  --buyers 400 --stock 100 --normal 60 --prep-ms 35000 --checkout-wait-ms 2000
```

The first command reproduces a load that **failed** the checks on this machine. The original run
used the earlier packaged JAR (`f2aef70233dc63c7`) with a fixed 250 ms wait. There were no late
buyers. k6 counted 100 hot payments, 51 sold out and 20 ordinary payments. The other 249 hot and
40 ordinary requests got `503 SERVICE_UNAVAILABLE`. The runner stopped before database reconciliation.
The counts on that row describe HTTP responses only. The longer wait is now configurable within
0–2,000 ms. The default remains 250 ms when admission is enabled.

| Pre-controller wait | Hot paid | Sold out | Ordinary paid | Global refusals | Hot-item retries |
| --- | ---: | ---: | ---: | ---: | ---: |
| 250 ms | 100 | 51 | 20 / 60 | 289 | 137 |
| 2,000 ms | 100 | 300 | 60 / 60 | 0 | 311 |

The second run used the final packaged application (JAR SHA-256 prefix `f5fe3429b47d82e9`).
All 460 buyers were ready at the scheduled start. All three application counters showed zero global
refusals. The 311 busy responses are retry attempts, including repeat attempts by the same buyer.
Only hot buyers were eligible for these retries. Ordinary buyers paid on their first checkout.
The final stock reading was zero. SQL found exactly 100 units marked reserved on the limited item
and 60 unreserved on the other. The 160 payments matched 160 orders, unique order numbers, merchant
receipts and paid notifications. The merchant group caught up on all six partitions.

| Event measured in the passing burst | Latency |
| --- | ---: |
| Hot buyer to final outcome including backoff, P99 | 1,891.01 ms |
| Ordinary buyer to paid, P99 | 500.87 ms |
| Capture to merchant receipt, P95 | 646.30 ms |

The longer wait absorbs this short burst by holding requests before they take a connection. With
sustained overload a longer queue can push a request past its client's deadline. This is one run
per setting on a shared host, with a simulated gateway. It provides no sustained throughput estimate
or guarantee for another environment. The choice of wait requires both rejection counts and tail latency.

### The same burst without the gate, 2026-12-17

The table above compares two waits, on two builds. To see what the gate itself does, the burst ran again on one
commit (`3884d25`, JAR SHA-256 prefix `179d43347b9fc1cf`) and on a build of it without the `addInterceptor` line of
`AdaptiveAdmission` (`816ab03082a0d6c9`), so the hash-worker control runs in both and only the checkout gate
differs. The per-item cap was off (`--hot-limit 0`) except in the last three rows, every run had a fresh stack, and
the runs with and without the gate alternated (gate, none, none, gate, ...); the 250 ms runs followed them. From
outside, one signed-in user per instance read its cart again 50 ms after each answer: its slowest answer during
the burst is what a request that is not a checkout waited. Values are medians with their range, and latencies are
those of the buyers who got an answer. A failed run records no receipt P95 and its stack is removed at once, so
those cells give the largest delay the instances' timers had reported by then; in one 18-connection run 11 of 357
receipts were not yet recorded.

| Buyers, hot + ordinary | Gate | Runs passed | Refused by the gate | Ordinary P95 ms | Hot P95 ms | Receipt P95 ms | Slowest cart read ms |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 400 + 60 | none | 5 of 5 | 0 | 578 [538–617] | 596 [587–629] | 783 [758–912] | 578 [566–621] |
| 400 + 60 | 2,000 ms | 5 of 5 | 0 | 666 [363–1,007] | 778 [632–999] | 753 [470–790] | 84 [53–116] |
| 400 + 60 | 250 ms | 0 of 2 | 351, 372 | | | | |
| 800 + 60 | none | 5 of 5 | 0 | 862 [820–955] | 875 [850–1,022] | 1,026 [919–1,092] | 867 [810–1,013] |
| 800 + 60 | 2,000 ms | 5 of 5 | 0 | 1,285 [1,127–1,513] | 1,458 [1,413–1,533] | 664 [577–848] | 103 [64–117] |
| 1,200 + 60 | none | 3 of 3 | 0 | 1,296 [1,242–1,406] | 1,330 [1,303–1,483] | 1,430 [1,391–1,573] | 1,349 [1,300–1,470] |
| 1,200 + 60 | 2,000 ms | 0 of 3 | 60, 114, 114 | 1,717 [1,694–1,787] | 2,058 [2,048–2,080] | all within 1,094 | 169 [166–182] |
| 1,200 + 60, 18 connections | none | 3 of 3 | 0 | 1,181 [1,080–1,313] | 1,257 [1,169–1,403] | 1,608 [1,193–1,715] | 1,258 [1,205–1,386] |
| 1,200 + 60, 18 connections | 2,000 ms | 0 of 3 | 272, 67, 211 | 1,925 [1,883–1,981] | 2,038 [1,987–2,097] | all recorded within 889 | 184 [168–188] |
| 400 + 60, cap 2 | none | 3 of 3 | 0 | 428 [359–444] | 2,599 [2,553–2,612] | 574 [574–586] | 449 [400–509] |
| 400 + 60, cap 2 | 2,000 ms | 3 of 3 | 0 | 629 [398–733] | 1,827 [1,817–1,894] | 584 [537–618] | 77 [63–80] |
| 400 + 60, cap 2 | 250 ms | 0 of 1 | 258 | | | | |

The gate makes no room. It moves the queue. Without it every checkout waits for one of the instance's ten
connections, and so does everything else. With it at most seven checkouts hold connections, the rest wait in
front of the controllers, and at least three connections are left for everything else. So other work keeps moving:
the cart read answered within 0.2 s instead of waiting out the burst (0.6 s at 400 buyers, 1.3 s at 1,200), and at
800 buyers the receipts arrived about 0.4 s sooner. The buyers pay for it with a longer queue of their own:
ordinary P95 was 0.4 s higher at 800 buyers. At 1,200 the queue outlasted the 2,000 ms maximum, and the gate turned
away 60 to 114 hot buyers whom the pool alone answered within 1.5 s; all 300 portions and all 60 ordinary orders
were still sold. On a budget of 18 connections (six per instance, four checkout slots) it turned away 67 to 272
buyers and with them 3 to 8 of the 60 ordinary orders, while the pool alone again answered everyone within 1.5 s,
without a connection timeout. In no burst did a gate serve more buyers than no gate.

With the per-item cap the gate also meters the arrivals at the permits: hot buyers met `STOCK_BUSY` less often
(294 to 333 answers against 407 to 453) and their P95 to a final answer was about 0.8 s lower. The 250 ms default
refused 56% to 81% of the buyers of a burst that passes without any gate, with the cap and without it: the 289
refusals above came from the wait, not from a load the instances could not serve.

A burst ends before the consumers fall behind. Overload that lasts does not: on one pod the gate refused about
one checkout in five and kept the receipts within two seconds, where the pool alone took payments a third faster
than the consumers delivered them, so the inbox fell further behind for as long as the load lasted, 16 to 18
seconds after a 60-second plateau
([pod runs](checkout-benchmarks.md#sustained-overload-of-one-pod-with-and-without-the-gate-2026-12-17)). These are
one to five runs per row on one laptop that also ran the load generator, with a simulated gateway.

```sh
python3 -B load-tests/resilience/run.py burst-1200-wait-2000 --only stock --partitions 6 --hot-limit 0 \
  --buyers 1200 --stock 300 --normal 60 --prep-ms 70000 --checkout-wait-ms 2000
```

Keep `--prep-ms` below Tomcat's 75-second keep-alive. With 100,000, the buyers who signed in first (about 480 of
the 1,260) had been idle for longer than that when the start signal came, and 31 to 68 of their checkouts per run
ended in `connection reset by peer` instead of an answer, in five of six runs, with the gate and without it. Those
runs are not in the table.
