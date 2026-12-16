# Checkout and recovery measurements

Local Docker runs on December 12, 2026. See the [runner and acceptance criteria](../load-tests/resilience/README.md).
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
