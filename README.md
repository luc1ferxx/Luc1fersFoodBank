# Luc1fer's Food Bank

English | [简体中文](README.zh-CN.md)

<p align="center">
  <strong>A production-shaped food ordering platform built around the hardest part of ordering software: making checkout correct.</strong>
</p>

<p align="center">
  <a href="https://github.com/luc1ferxx/Luc1fersFoodBank/actions/workflows/ci.yml"><img src="https://img.shields.io/github/actions/workflow/status/luc1ferxx/Luc1fersFoodBank/ci.yml?branch=master&style=for-the-badge&label=CI" alt="CI" /></a>
  <img src="https://img.shields.io/badge/Java-21-b07219?style=for-the-badge" alt="Java 21" />
  <img src="https://img.shields.io/badge/Spring%20Boot-4.2-6db33f?style=for-the-badge" alt="Spring Boot 4.2" />
  <img src="https://img.shields.io/badge/React-19-61dafb?style=for-the-badge" alt="React 19" />
  <img src="https://img.shields.io/badge/PostgreSQL-16-4169e1?style=for-the-badge" alt="PostgreSQL 16" />
  <img src="https://img.shields.io/badge/Redis-7-dc382d?style=for-the-badge" alt="Redis 7" />
  <img src="https://img.shields.io/badge/Kafka-3.9-231f20?style=for-the-badge" alt="Kafka 3.9" />
</p>

Customers order food, merchants accept and prepare it, riders deliver it, and admins handle refunds and recovery. All
four roles share one Spring Boot backend and one React app. Nothing is deployed: there is no live instance and no real
traffic. CI renders and validates the Kubernetes overlays, and the release workflow's deploy jobs stay off until a
cluster exists. Every measurement below comes from local runs on one laptop.

> Keep the critical business transaction correct first. Distribute side effects only after the database commit.

---

## Highlights

- **Correct checkout**: idempotency keys, row locks on the cart, menu item stock that cannot oversell, and money stored
  with its currency.
- **Transactional outbox → Kafka**: order changes and their events commit together. Events stay in order per order,
  follow published JSON schemas, and are deduplicated by every consumer.
- **Event-driven fulfilment**: merchant inbox, deadlines, rider dispatch and order completion run as separate modules
  that react to Kafka events and change an order's state only through one command interface, `OrderLifecycleCommands`.
- **Declared state machines** for orders, deliveries, after-sales cases and refunds.
- **After-sales refunds**: merchant answers, counter-offers, platform arbitration, deadlines, and retried refunds.
- **Live consoles**: the server pushes change signals over SSE, and a slower poll is kept as a fallback.
- **Two-level catalog cache**: Caffeine in front of Redis, evicted after commit and once more a second later, with a
  breaker that stops waiting on a hung Redis.
- **Virtual threads**: requests run on Java 21 virtual threads, and password hashing has platform threads of its own,
  so a login's BCrypt check never holds a carrier thread.
- **Read replicas (optional)**: read-only transactions go to a replica within a lag bound, and a session reads the
  primary for a short window after its own writes.
- **Operable**: OpenTelemetry tracing, Prometheus metrics and alerts, Grafana, dead-letter replay, Kubernetes manifests
  and a gated CI/CD pipeline. A pod lost mid-transaction frees its row locks within a minute of its last statement
  (about two minutes if a result was still being sent) and its connection slot within about two minutes; a silent
  primary times out after 15 s.

---

## Architecture

```mermaid
flowchart TB
  Browser[React app] -- REST + SSE --> API[Spring Boot API]
  API --> DB[(PostgreSQL)]
  API --> Redis[(Redis: sessions, cache, rate limits, push fan-out)]
  DB --> Outbox[Outbox publisher]
  Outbox --> Kafka[(Kafka)]
  Kafka --> Modules[Merchant inbox / deadlines / dispatch / notifications / after-sales]
  Modules --> DB
  Modules -. failed records .-> DLT[(Dead letters, admin replay)]
```

| Layer | Stack |
| --- | --- |
| Frontend | React 19, strict TypeScript, Vite, Vitest |
| Backend | Java 21 (requests on virtual threads), Spring Boot 4.2, Spring Security 7, Spring Data JDBC, Flyway |
| Data and messaging | PostgreSQL, Redis, Kafka |
| Observability and delivery | OpenTelemetry, Prometheus, Grafana, Docker, Kubernetes (kustomize), GitHub Actions |

---

## The path of one order

Each step commits its change and its event together in PostgreSQL; the outbox publisher then sends the event to Kafka,
and the next module of the same app reacts to it. Left out here are preparing, pickup, notifications and deadlines: see
[all events](docs/fulfilment.md#event-flow). [The checkout](docs/correctness.md#checkout) has a diagram of its own.

```mermaid
%%{init: {"sequence": {"actorMargin": 30}}}%%
sequenceDiagram
  actor C as Customer
  participant O as Order module
  participant DB as PostgreSQL
  participant K as Kafka
  participant F as Merchant, dispatch
  C->>O: pays
  O->>DB: order, payment<br/>+ order.paid,<br/>stock last
  O-->>C: PAID
  DB->>K: order.paid
  K->>F: merchant inbox,<br/>repeats dropped
  F->>O: merchant accepts
  O->>DB: ACCEPTED<br/>+ order.accepted
  DB->>K: order.accepted
  K->>F: assign a rider
  F->>DB: rider delivers: DELIVERED + delivery.delivered
  DB->>K: delivery.delivered
  K->>O: complete the order
  O->>DB: COMPLETED<br/>+ order.completed
```

### Where to read the code

| Step | Class | Look at |
| --- | --- | --- |
| 1 | [`CartService`](backend/src/main/java/io/github/luc1ferxx/foodbank/service/CartService.java) | `checkoutWithIdempotency` and `checkoutInternal`: cart lock, replay, version check, the writes |
| 2 | [`StockService`](backend/src/main/java/io/github/luc1ferxx/foodbank/service/StockService.java) | `reserve`: why the last portion is sold once |
| 3 | [`OrderEventOutboxService`](backend/src/main/java/io/github/luc1ferxx/foodbank/service/OrderEventOutboxService.java), [`OutboxEventPublisher`](backend/src/main/java/io/github/luc1ferxx/foodbank/messaging/OutboxEventPublisher.java) | `enqueueOrderEvent` stores the event with the order, `publishPendingEvents` sends it after the commit |
| 4 | [`MerchantInboxService`](backend/src/main/java/io/github/luc1ferxx/foodbank/fulfilment/merchant/MerchantInboxService.java) | `handle`: a consumer that a repeated or late event cannot harm |
| 5 | [`OrderStateMachine`](backend/src/main/java/io/github/luc1ferxx/foodbank/model/OrderStateMachine.java), [`OrderService`](backend/src/main/java/io/github/luc1ferxx/foodbank/service/OrderService.java) | the declared transitions, and `applyTransition`, the only place that changes an order's status |
| 6 | the test [`StockPostgresIntegrationTests`](backend/src/test/java/io/github/luc1ferxx/foodbank/StockPostgresIntegrationTests.java) | `twoCheckoutsOfTheLastOne_shouldSellItOnce`: a race run in both orders by row locks, not by timing |

---

## Checkout under contention

- **The last portion is sold once.** A conditional `UPDATE` at the end of the checkout transaction takes the stock: 400
  buyers paying at the same instant for the last 100 portions got exactly 100 paid orders and 300 `409 OUT_OF_STOCK` in
  each of nine runs ([Stock](docs/correctness.md#stock)).
- **Nobody pays for a cart they did not see.** The page sends the cart's ID and version with every cart edit and with
  the checkout; a cart that changed on another device answers `409 CART_CHANGED`
  ([Cart confirmation](docs/cart-confirmation.md)).
- **A retry does not order twice.** The result is stored under the `Idempotency-Key` in the order's own transaction, so
  a retry gets the same order back ([Checkout](docs/correctness.md#checkout)).
- **The merchant hears of every paid order.** The event commits with the order, so a Kafka outage only delays it. Behind
  100,000 pending events with stale table statistics, the publisher's claim takes 0.4-0.5 ms instead of 3.5 s
  ([Outbox](docs/correctness.md#outbox-and-kafka),
  [measurement](docs/operations.md#8-event-contracts-and-per-aggregate-order-v9-v9_2-v13-v14)).
- **Faults were tried**: a Redis election, the loss of a Kafka leader, a killed consumer and a failing refund provider.
  At the end of a run the paid orders were reconciled against the merchant's inbox, and none was missing
  ([Fault lab](docs/resilience.md)).
- **Load shedding is there and off by default.** It refuses some checkouts and slows sign-ins so that merchants hear of
  the other orders in time ([when it pays](docs/operations.md#17-merchant-receipts-and-admission),
  [measurements](docs/checkout-benchmarks.md)).

## Measured

On one 15-core laptop that also ran the Docker services and the load: k6 for the load runs, and a row measured another
way names how (a Chromium browser, psql, SQL timings or a JUnit probe on Testcontainers). Each row links to its conditions. Rows dated December 2026 come from Java 21
builds; the undated rows predate the move to Java 21 (their load tests ran on Java 17 with Tomcat's 200 request
threads) and were not repeated. Order-flow runs before 2026-12-12 used the script's earlier request mix, which it now
runs as `CATALOG=full CART_CONFIRM=legacy`. The first request-threads row was measured before password hashing moved
off the carrier threads and before the session remembered the customer id; the row after it compares the builds
before and after those two changes.

| What | Result | Details |
| --- | --- | --- |
| Stock precheck at checkout, 20 limited items all in stock (JUnit probe on PostgreSQL 16, 2026-12-12) | 21 SELECTs → 1 (1 and 5 items: 2 → 1 and 6 → 1); the precheck only, not the whole checkout | [Measuring the ordering path](docs/checkout-benchmarks.md#how-many-times-does-the-early-check-read-postgresql) |
| First screen of the ordering page, the restaurant list and one menu, at 1,000 restaurants and 10,000 items copied from the demo data (JUnit probe, 2026-12-12) | 3,051,108 → 182,791 bytes of uncompressed JSON (94%), cold cache loads 1,001 → 2; at the demo's 3 restaurants 10,500 → 3,533 bytes | [Measuring the ordering path](docs/checkout-benchmarks.md#how-much-does-the-page-fetch-before-the-first-menu-is-shown) |
| Checkout flows started at 120/s for 65 s, each signing in, current request mix (2026-12-12) | 7,800 paid and all 7,800 in the merchant inbox, payment-to-inbox P95 572 ms, checkout P99 71.4 ms; one run | [Local results](docs/checkout-benchmarks.md#local-results-2026-12-12) |
| Catalog reads through the two-level cache, 50 VUs | 16.1k → 52.5k req/s, p99 9.2 → 2.8 ms; 4 of 5.0M reads reached PostgreSQL | [Catalog Caching](docs/correctness.md#catalog-caching) |
| A guest's page view in a Chromium browser, before vs after caching and gzipping the frontend's files (2026-12-11) | first view 353 → 123 KB transferred (the JS bundle 298 → 89 KB); a repeat view 15 requests and 342 KB → 2 requests and 1.7 KB (4 requests and 2.3 KB once the catalog's 30 s have passed and it answers `304`) | [Catalog Caching](docs/correctness.md#catalog-caching) |
| A signed-in browser's public reads (the page, its files, the catalog, a `404`), before vs after they stopped reading the session (2026-12-11) | 6 session commands to Redis each → 0, while `/me` and `/cart` keep their 4; with Redis paused, the JS bundle and a menu still in the L1 cache answer `200` in 2-3 ms instead of `500` after 2 s, and `/cart` fails after 0.5 s instead of 1.5 s | same |
| Order flow (login, menus, cart, checkout, order list), 300 VUs | 820 req/s, p95 82 ms, p99 270 ms, no failed request | [Connections: listener threads and the pool](docs/operations.md#connections-listener-threads-and-the-pool) |
| The same at 500 VUs | 1,120 req/s; the machine's CPU is the limit, with 20 or 30 database connections alike | same |
| Consumer threads per listener, 500 VUs (2026-10-21, Java 17, older build) | a paid order reaches the merchant inbox in 2.2 s (p95) with 3 threads, in 44 s with 1 | same |
| Requests on virtual threads vs Tomcat's 200 threads, Java 21, one run each (2026-12-01) | the same req/s and 189 platform threads instead of 369; 500 VUs: p95 480 → 199 ms through faster logins, but cart, checkout and order-list p99 up 41-66%; 700 VUs: menu p99 260 → 110 ms, but cart, checkout and order-list p99 about 360 → 1,000 ms and 3 requests got `503` waiting for a connection (none in a second run); JFR saw no pinned park, and 79 monitor waits of 1-17 ms, all in library code | [Request threads: virtual threads](docs/operations.md#request-threads-virtual-threads) |
| Password hashing on its own threads and the customer id kept in the session, before vs after (2026-12-03) | one 2-CPU container, 50 VUs signing in every iteration (two runs before, one after): every request but the login p95 133-155 → 5 ms and p99 228-319 → 24 ms, logins p95 213-241 → 145 ms, 131 → 141 req/s; on kept sessions at 28 iterations/s nothing waited in either build (p99 7.4 ms) and the pool lent 17% fewer connections; 500 VUs on the laptop's 15 busy CPUs (two pairs): cart, checkout and order-list p99 down 29-44%, but menu p99 up 29-37%, the login median up, and a paid order reached the merchant inbox in 42-45 s (p95) instead of 5.6-7.0 s | [Request threads: virtual threads](docs/operations.md#request-threads-virtual-threads) |
| Stock race: 400 buyers pay at the same instant for the last 100 units of one dish (rerun 2026-12-03) | exactly 100 paid and 300 got `409 OUT_OF_STOCK` in each of 3 runs of two builds, as in the first 3 runs on Java 17 (no other error, 0 left); all 400 answered within 0.22-0.34 s on the newer build (0.28-0.41 s on the older) | [Stock](docs/correctness.md#stock) |
| Outbox claim query timed in SQL on PostgreSQL 15, 100k unpublished events behind 1M published ones | 115-225 ms → 0.1 ms with the partial index | [ADR 0001](docs/adr/0001-order-sharding.md#what-the-repository-measured) |
| The outbox on 500,000 published rows, before vs after (psql on PostgreSQL 16, 2026-12-11) | a claim of 200 while the table's statistics predate the backlog: 51-59 ms, 226-234 ms and 3.5 s behind 2,000, 10,000 and 100,000 pending events → 0.3-0.5 ms; the hourly cleanup on each pod, with 100,000 events still pending, 63-79 ms → 0.01-2.3 ms; the per-scrape count of published rows (11-30 ms) removed | [Event contracts and per-aggregate order](docs/operations.md#8-event-contracts-and-per-aggregate-order-v9-v9_2-v13-v14) |
| A pod's monitoring overhead, before vs after (2026-12-11) | series with a broker 5,093 → 1,093 (Kafka client meters 4,028 → 99), scrape 1,125 → 200 KB; CPU per request of a signed-in loop 180 → 154 µs (9,293 → 9,922 requests/s); a start with no broker 92,523 → 511 log lines ([logs](docs/operations.md#logs)) | [Metrics and the management port](docs/operations.md#metrics-and-the-management-port) |
| One pod at the base limits (1Gi, 2 CPUs), G1, the heap at 75% of the limit | at 30 VUs, 79 req/s of the order flow with GC pauses of 5 ms on average and 9 ms at most; saturated at about 120 req/s (100 VUs: p95 1.2 s, 0.18% failed, 696 MiB at peak) | [Container image](docs/operations.md#3-container-image) |
| A 1Gi pod whose heap fills up, before vs after (2026-12-11) | heap at 75% of the limit: OOM-killed by the kernel (exit 137) before its heap filled (685 of 768 MiB committed 4 s before), no heap dump, no log line; at 55%: `OutOfMemoryError`, a 39-41 MB heap dump in 3-4 s and exit 3, its anonymous memory 89-101 MiB under the limit at 30 and 100 VUs | [Container image](docs/operations.md#3-container-image) |
| One pod (2 CPUs) at its CPU limit with 18 database connections instead of 30 (2026-12-11) | 907-915 vs 918-928 req/s (two runs each), p95 in the application 25.6 vs 25.3 ms (one run each), no connection timeout; a connection borrow waited 0.8-1.0 vs 0.2-0.3 ms on average (400 VUs signing in once) | [Kubernetes](docs/operations.md#4-kubernetes) |

---

## Quick Start

### With Docker only

```sh
docker compose -f deploy/observability/docker-compose.yml --profile app up -d --build onlineorder
```

In a clone of this repository, this builds the app from source and starts it with PostgreSQL, Redis, Kafka and the demo
data; the first run downloads about 1 GB. Open [http://localhost:8080](http://localhost:8080) for the page and
[http://localhost:8080/swagger-ui/index.html](http://localhost:8080/swagger-ui/index.html) for the API. Ports 8080 and
8081 (the app) and 4317, 4318 and 3200 (tracing) must be free, or choose others with `APP_HTTP_PORT`,
`APP_MANAGEMENT_PORT`, `OTEL_GRPC_PORT`, `OTEL_HTTP_PORT` and `TEMPO_PORT`, in that order. To stop it, run
`docker compose -f deploy/observability/docker-compose.yml --profile app down`; the database stays until `down -v`.

### From source

You need Java 21, Node 24.15+ on the 24 line (22.22.2+ on the 22 line or 26+ also work; Node 23 and 25 do not) and
Docker. Stop the stack above first: both use port 8080.

```sh
# 1. PostgreSQL (5433), Redis (6379) and Kafka (9092)
(cd backend && docker compose up -d)

# 2. Frontend dependencies, first: starting the backend builds the frontend
(cd frontend && npm ci)

# 3. Backend with demo restaurants and accounts; it also serves the page, and keeps running
(cd backend && FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo ./gradlew bootRun)

# 4. Optional, in a second terminal: frontend dev server on 3000, which only adds live reload
(cd frontend && npm start)
```

Open:
- [http://localhost:8080](http://localhost:8080) for the app, and [http://localhost:3000](http://localhost:3000) too if
  step 4 runs;
- [http://localhost:8080/swagger-ui/index.html](http://localhost:8080/swagger-ui/index.html) for the API.

**Without PostgreSQL and Kafka:** after step 2, `(cd backend && SPRING_PROFILES_ACTIVE=h2 ./gradlew bootRun)` runs
the backend on H2. Kafka is off in this mode, so an order never reaches the merchant or rider console; use the Docker
command to see those. Redis is still needed, and it keeps the sessions while the H2 database is new at every start, so
sign out and in again after a restart. Add the `demo` profile (`h2,demo`) for short after-sales deadlines; see
[docs/after-sales.md](docs/after-sales.md#after-sales-demo).

### Demo logins

| Demo login | Password | Roles |
| --- | --- | --- |
| `demo@example.com` | `demo123` | customer and admin |

The demo seed (`backend/src/main/resources/db/demo`) also creates a merchant login per restaurant and three rider
logins on duty; [docs/fulfilment.md](docs/fulfilment.md#provisioning-merchants-and-riders) lists them and how an admin
provisions more. The tabs of one browser share one login, so to play two roles at once use a second browser or a
private window.

### What each role sees

| Role | Workspace |
| --- | --- |
| Customer | Menus, cart, checkout, orders with history, notifications, refund requests |
| Merchant | The restaurant's orders (accept, reject, prepare) and its refund requests |
| Rider | Duty switch and own deliveries (picked up, delivered) |
| Admin | Merchant and rider accounts, order tools, dead-letter replay, refund arbitration and retries |

A user with several roles switches between workspaces with tabs. Details:
[docs/frontend-workspaces.md](docs/frontend-workspaces.md).

---

## Tests

```sh
# Backend (Testcontainers suites need Docker)
(cd backend && ./gradlew test -x buildFrontend -x syncFrontendBuild --no-daemon)

# Frontend
(cd frontend && npm ci && npm run typecheck && npm run lint && npm test && npm run build)
```

CI runs the backend's 2,000+ tests in four shards (PostgreSQL, Kafka and Redis in Testcontainers), then coverage gates
(95% of lines, 86% of branches), SpotBugs, CodeQL and config linting. The release workflow scans the image with Trivy
and fails on a fixable HIGH or CRITICAL finding, keeps an SBOM with the run, and rehearses every Monday on master
without pushing. A workflow of its own builds and starts the app with the Docker command above, every Monday and for a
pull request that changes the image's build files, and checks that the page and the demo restaurants answer. See
[docs/testing.md](docs/testing.md) for every command.

---

## Project Layout

```text
backend/        Spring Boot app: controllers, services, fulfilment modules, after-sales, messaging, Flyway migrations
frontend/       React + TypeScript client
deploy/         Kubernetes manifests and the observability stack (Prometheus, Grafana, Tempo)
load-tests/     k6 load tests, the harness for measured runs (bench/) and the multi-instance fault lab (resilience/)
docs/           design notes, operations runbook and ADRs
```

---

## Documentation

| Topic | Where |
| --- | --- |
| REST endpoints | [docs/api.md](docs/api.md) |
| Checkout, stock, money, time, order states, outbox, event contracts, caching, read replicas, security and rate limits | [docs/correctness.md](docs/correctness.md) |
| Cart confirmation: the cart ID and version on every edit and checkout | [docs/cart-confirmation.md](docs/cart-confirmation.md) |
| Measuring the ordering path: stock probe, first screen, payment to merchant inbox, admission | [docs/checkout-benchmarks.md](docs/checkout-benchmarks.md) |
| Multi-instance fault lab: hot items, Redis Sentinel, Kafka leader loss, partition takeover, refund circuit | [docs/resilience.md](docs/resilience.md) |
| Order fulfilment: merchant inbox, deadlines, dispatch, out-of-order events | [docs/fulfilment.md](docs/fulfilment.md) |
| After-sales refunds and the after-sales demo | [docs/after-sales.md](docs/after-sales.md) |
| Push signals (SSE) | [docs/push-signals.md](docs/push-signals.md) |
| Data tier: partitions, order numbers, sharding plan | [docs/data-tier.md](docs/data-tier.md) |
| Frontend workspaces | [docs/frontend-workspaces.md](docs/frontend-workspaces.md) |
| Tests and useful commands | [docs/testing.md](docs/testing.md) |
| Deployment, observability, CI/CD, runbooks | [docs/operations.md](docs/operations.md) |
| Design decisions | [docs/adr/](docs/adr/) (0001 sharding, 0002 state machines and after-sales in Chinese with an English summary, 0003 push signals) |
| Known limitations | [docs/limitations.md](docs/limitations.md) |
| Working on the code | [AGENTS.md](AGENTS.md) |

---

## Limitations

This is a demo, so some parts are simulated or missing:

- **Simulated:** payment and refunds.
- **Missing:** taxes, discounts, tips and currency conversion.
- **Stock**: the menu shows none, so a sold-out item shows up at payment, and the cart reserves nothing.
- **Kafka** delivery is at-least-once, and consumers deduplicate.
- **Push** is best effort, with polling as the fallback.
- **Sharding** is planned, not built.

The full list is in [docs/limitations.md](docs/limitations.md).

---

## License

[MIT](LICENSE)
