# Testing and Verification

Run the normal backend verification path:

```sh
(cd backend && ./gradlew test -x buildFrontend -x syncFrontendBuild --no-daemon)
```

The test classes run in parallel JVMs: half the machine's CPUs, at most 4 (`maxParallelForks` in `backend/build.gradle`).
Each JVM starts its own Testcontainers, so a Docker host with little memory may want fewer: `-PtestForks=2`, or
`-PtestForks=1` to run the classes one after another, which is also the way to tell a real failure from one caused by
the load of the other forks.

Type-check, lint, test, and build the React app:

```sh
(cd frontend && npm run typecheck && npm run lint && npm test && npm run build)
```

`npm run typecheck` runs `tsc --noEmit` (strict TypeScript). `npm test` runs Vitest with jsdom and React Testing Library against an in-memory fake API (login, cart and the clear-cart dialog, checkout success and failure, Idempotency-Key reuse on retry, session expiry, stale responses, rate-limited requests (the `Retry-After` copy, errors on the menu card used, a refused checkout retried with its key), polling, order status history, role-based workspaces, the merchant, rider, and admin consoles, and the after-sales screens of all three, with the customer's and the admin's Idempotency-Key reuse across workspace switches). `npm run build` writes `frontend/build` and fails if `index.html` contains an inline script, which the backend CSP would block, or if a file in `build/static/` outside `demo/` has no content hash in its name (the backend lets browsers keep those a year), as anything put in `public/static/` would.

Build the backend jar with embedded frontend assets:

```sh
(cd backend && ./gradlew bootJar --no-daemon)
```

The test suite covers:

- checkout idempotency, rollback, and concurrent checkout behavior
- menu item stock on PostgreSQL and H2 (`StockH2IntegrationTests`, `StockPostgresIntegrationTests`): paid checkouts
  and an admin's unpaid one taking it (a customer's unpaid checkout is `403` and takes nothing), `409 OUT_OF_STOCK`
  from the early check and from the take leaving nothing behind (a retry with the same key then goes through),
  replays taking nothing more, every cancel path giving it back once but not after the pickup, limits changed after
  the order, the take and the give-back in ascending menu item id whatever order the cart had, the check constraint,
  a checkout waiting longer than `lock_timeout` answered `503` with `Retry-After` (its retry with the same key pays;
  the lock timeout is a `CannotAcquireLockException` on PostgreSQL and a `QueryTimeoutException` on H2), and the
  admin API with its 400, 401, 403 and 404; on PostgreSQL, two checkouts for
  the last unit, a checkout refused for its second item, a checkout racing a cancel and a limit removed while a
  checkout waits, each in both serial orders (`PostgresRowLocks`), the item rows a waiting take or give-back already
  holds (a `NOWAIT` probe), a cart add next to an uncommitted take, a burst of concurrent checkouts selling exactly
  what is left, and a lock timeout being a transient failure for the Kafka listeners; the service's branches
  (`StockServiceTests`)
- cart identity checks and version conflicts, a replay after another device changed the cart, and rollback between
  clearing the old lines and adding the new one ([cart confirmation](cart-confirmation.md))
- the measured SELECT count per delivery page on PostgreSQL (`DeliveryPagePostgresTests`), the merchant queue
  plans on 30,000 inbox rows (`MerchantQueueQueryPlanTests`), cursor scope and full waiting count
- a receipt scan that distinguishes missing rows from a failed probe (`MerchantReceiptMonitorTests`), the age of the
  oldest overdue refund or deadline, unknown rather than 0 after a failed read (`OverdueWorkMonitorTests`), checkout
  saturation, slot release and gradual hash worker recovery (`AdaptiveAdmissionTests`)
- order status transition rules and rollback behavior
- outbox publish success, retryable failure, max-attempt failure, and admin retry
- Kafka consumer deduplication and notification idempotency
- dead-letter replay across two attempts (`DeadLetterRedeliveryH2IntegrationTests`) and an invalid JSON replay that
  traverses Kafka and must fail its original PostgreSQL row (`ContainerizedOrderFlowTests`)
- dead letters that used to stall their DLT partition stored, counted and followed by
  the next record of the partition: a tombstone, U+0000 in a value, a key, an event id and the error that quotes it,
  and an event id over the schema's 200 characters, end to end on PostgreSQL and Kafka (`ContainerizedOrderFlowTests`),
  with each replacement in `DeadLetterProcessingServiceTests`
- two-level catalog cache: L1/L2 hits, single-flight loading, TTL jitter, typed Redis round trips, pub/sub invalidation between instances, eviction only after commit, HTTP `ETag`/`304`, fallback to the database when Redis refuses connections, and latency bounds when Redis hangs (paused container)
- a session Redis cannot read or save: `503` with `Retry-After` and one WARN line of the filter, nothing left of the answer
  a handler had written, while a bug or an answer already on its way keeps its ERROR line (`RequestTraceFilterTests`),
  and a signed-in request while Redis is paused, whose session works again afterwards (`CatalogRedisHangIntegrationTests`)
- the frontend's files and public reads (`WebConfigIntegrationTests`): hashed files kept a year as `immutable`, demo pictures a day without `Last-Modified`, the page and a missing file `no-store`, JS, CSS and SVG gzipped; a signed-in browser's page, files, catalog reads and `404` sending Redis no session command while `/me` still does; and with read replicas and Redis hung, a signed-in catalog read answered from the primary (`ReadReplicaSessionStoreOutageTests`)
- authentication, login lockout (a locked account's login, with a right or a wrong password, answered `401` without
  extending or resetting the lock), session handling, a signup and both login outcomes waiting longer than
  `lock_timeout` behind a `SHARE` lock on `customers` answered `503` with `Retry-After`, a right and a wrong
  password alike, neither creating, replacing nor dropping a session, a locked or a disabled account's login with
  either password answered the same `503` without creating one, and a login whose account lookup times out answered
  the same without counting a failed attempt (`StockPostgresIntegrationTests`), the same `503` for a login whose
  lookup or own update gets no pooled connection within `connection-timeout`, also as the read-replica routing reports
  it (`TransientDataAccessResourceException` over Hikari's exception), with either password and without a session or
  a counted attempt, while an update that fails for another reason still escapes (`LoginPoolTimeoutTests`,
  on H2), the login lookups using the `LOWER(email)` indexes on PostgreSQL
  (`LoginEmailIndexPostgresTests`), and rate limiting: every write mapping covered by a bucket and
  taking its ids as `\d+` (`RateLimitedRouteMappingTests`), each bucket's `Retry-After` (`RateLimitingFilterTests`),
  and on a real Redis the capacity, the refusal with `Retry-After`, the refill, separate buckets per login, address
  and route, and the key's expiry (`RateLimitingFilterRedisIntegrationTests`)
- password hashing off the request threads: hashes and checks on the encoder's own platform threads while the callers
  wait without keeping their carriers, the refusal at once when every thread hashes and the queue is full, the
  pool's meters at that moment (busy threads, full queue, one refusal), an interrupted waiter and the close
  (`OffCarrierPasswordEncoderTests`); a real login checked on a `password-hash-N`
  thread and in no transaction, a signup hashing before its transaction begins, and busy hashing answered `503` with
  `Retry-After`: a login with a known or an unknown email, a locked or a disabled account's and the first one after a
  start, each without a session or a counted failed attempt, and a signup, which creates no account
  (`PasswordHashingIntegrationTests`, on H2)
- the customer id a session remembers: one read by email for the requests of a session, the database's answer again
  once the id is 5 minutes old, never the first login's id after a second login sent with the same session cookie,
  and no session created for a request without one (`SessionCustomerIdTests`, through the form login and a Redis
  container; the branches in `CustomerServiceTests`), while a push stream takes its customer from the database
  (`PushStreamEndpointTests`)
- what is left of a session when a logout deletes it in the middle of another request's save counting as no session:
  `401`, the rest of it deleted, and a login sent with its cookie working; and a push stream that ends after its logout
  leaving the deleted session alone, without an ERROR line (`RedisSessionFormatTests`)
- CSRF without a token: a write the browser marks `same-site` or `cross-site` (`Sec-Fetch-Site`) answered `403`
  before its handler, the login or the logout runs, and the same write `same-origin` or without the header reaching
  the handler (`ApiContractIntegrationTests`)
- API contract and operational metrics behavior
- order fulfilment: merchant scoping and authz, accept-versus-timeout races, concurrent deadline pollers and rider
  assignment, duplicate and out-of-order (replayed) event deliveries (`FulfilmentPostgresIntegrationTests`), the
  merchant's PAID list keeping the orders received first when more wait than a page holds
  (`MerchantOrderInboxH2IntegrationTests`), and end to end on PostgreSQL, Redis and Kafka: pay -> accept ->
  deliver -> complete with and without the merchant's `PREPARING`, once through the rider API
  (`FulfilmentFlowContainerTests`), and the accept timeout at a staffed and an unstaffed restaurant and the payment
  timeout (`FulfilmentTimeoutContainerTests`)
- event contracts and order: every published schema unchanged, valid and listed, every version accepting its samples
  and `BACKWARD` versions compatible both ways with the versions before (`EventSchemaContractTests`, with fixture sets
  that break each rule); producer and consumer validation, including dead-lettering on the first attempt end to end
  (`ContainerizedOrderFlowTests`); two publishers with induced failures never publishing an aggregate's events out of
  order, a `FAILED` head blocking its aggregate until retried or abandoned, a backlog drained in one run, and
  sequences under concurrent writers (`OutboxAggregateOrderingPostgresTests`, on H2 `OutboxSequenceAllocatorH2Tests`); the V9 backlog numbering and head index, and the claim probing it per candidate when the statistics predate the backlog (`OutboxAggregateSequenceMigration*Tests`); the outbox cleanup reading only the expired rows (`OutboxCleanupQueryPlanTests`);
  consumers skipping stale events (`StaleEventPostgresIntegrationTests`)
- staff accounts: provisioning, `GET /me`, the role matrix, deactivation on the next request, dispatch to active
  on-duty riders only, and a rider never reaching another rider's delivery (`StaffAccountsPostgresIntegrationTests`)
- read replicas, on a real primary and streaming replica (official image, `pg_basebackup`): which transactions read
  the replica, read-your-writes after a session's own write, lagging, stopped and hung replicas falling back to the
  primary (`ReadReplicaRoutingIntegrationTests`), and the whole order flow with routing on
  (`FulfilmentReplicaRoutingContainerTests`)
- 64-bit keys and the audit trails: an order with ids past 2^31 through checkout and fulfilment on PostgreSQL and H2
  (`LargeId*IntegrationTests`), upgrading a populated V6 database (`KeyWideningMigration*Tests`), the online key swap
  and history repair runbook (`SchemaRolloutPostgresTests`), order status history and its actors
  (`OrderLifecycleCommandsTests`, `FulfilmentPostgresIntegrationTests`), the audit log of admin and staff actions
  (`AuditLogIntegrationTests`, `StaffAuditIntegrationTests`), and `DELETE /cart` (`CartClearIntegrationTests`)
- the data tier: upgrading a populated V8 database to monthly partitions and numbered orders on PostgreSQL and H2
  (`ScaleMigration*Tests`), partition creation, row moves out of the default partition (also with a writer racing the
  move), the lock order against a status change, a write queued behind the job's waiting lock request committing
  once the job gives up, retention drops, the maintenance lock and metrics
  (`PartitionMaintenancePostgresIntegrationTests`), deduplication across partitions under concurrency, including two
  marks of one key racing into different months (`ProcessedEventDedupAcrossPartitionsPostgresTests`), the Snowflake generator's uniqueness, monotonicity,
  clock steps and worker-id bounds (`SnowflakeIdGeneratorTests`), leased worker ids with takeovers and clock skew
  (`WorkerIdLeasePostgresTests`), and order numbers through checkout and notifications (`OrderNumber*IntegrationTests`)
- money: `Money` arithmetic, HALF_EVEN rounding and currency rules (`MoneyTests`), upgrading a populated V8 database
  to currencies and `NUMERIC(12,2)`, including a price that does not fit (`MoneyCurrencyMigration*Tests`), a euro
  checkout with exact totals, its event and the database's single-currency carts on PostgreSQL and H2
  (`CurrencyCheckout*IntegrationTests`), the `currency` fields of the API (`ApiContractIntegrationTests`), and the
  frontend's decoding and formatting (`src/lib/format.test.ts`, `src/api/client.test.ts`, `src/App.test.tsx`)
- state machines: the declaration checks of the generic component (`StateMachineTests`), and for the order, delivery,
  after-sales and refund machines the decision of every trigger from every state, the allowed actors, the guards and
  the Mermaid drawing (`OrderStateMachineTests`, `DeliveryStateMachineTests`, `AfterSalesStateMachineTests`,
  `RefundStateMachineTests`)
- after-sales on PostgreSQL and H2: requests, eligibility, the second request and idempotent replays
  (`AfterSalesApi*IntegrationTests`), each timeout's outcome, answers racing their timeout, late answers refused and
  failed firings backing off (`AfterSalesDeadline*IntegrationTests`), refund retries, give-ups, reclaimed leases, a
  stalled executor against its reclaimer, lost replies, mismatched receipts and claims that skip locked rows (`RefundExecutor*IntegrationTests`),
  automatic refunds of cancelled orders (`CancellationRefund*IntegrationTests`), arbitration and refund retries
  (`AfterSalesAdmin*IntegrationTests`), the merchant's inbox and answers
  (`MerchantAfterSales*IntegrationTests`); races run every serial order of two commands by queueing them on a
  held row lock (`PostgresRowLocks`); the `demo` profile without Kafka (`AfterSalesDemoProfileTests`); and end to end
  on PostgreSQL, Redis and Kafka through the three roles' APIs, each refund failing once first: approve, counter-offer,
  rejection and partial arbitration, the merchant timeout, a cancelled paid order, and a second request after a
  withdrawal (`AfterSalesFlowContainerTests`)
- module boundaries, checked with ArchUnit on the compiled main classes (`ArchitectureTests`, one test per rule of
  AGENTS.md): `service` and `model` do not depend on `aftersales`, nor does the merchant module; the timeout module
  does not depend on the merchant module; no fulfilment module uses another one's repositories or entities, or
  `OrderService` or `OrderRepository` instead of `OrderLifecycleCommands`; `push` uses no repository outside it; and
  the state machines (`statemachine` and the `*StateMachine` declarations) depend on no repository, JDBC,
  transaction or Spring bean

Some integration tests use Testcontainers and require Docker. Tests annotated with `@Testcontainers(disabledWithoutDocker = true)` may skip when Docker is unavailable. Gradle cannot see whether Docker runs, so a `test` run that skipped tests is never reused (`outputs.upToDateWhen` in `backend/build.gradle`) and the next one runs again; still check that no test is skipped.

The backend runs on Spring Boot 4.2; [docs/spring-boot-4-migration.md](spring-boot-4-migration.md) lists what changed from Spring Boot 3 (packages, Jackson 3, Spring Security 7, test annotations, configuration properties, the versioned session namespace, the H2 pin) for porting older code.


## Checkout measurements

[Checkout measurements](checkout-benchmarks.md) gives the commands and sample sizes for inventory SELECT counts,
catalog response bytes and payment-to-inbox latency. The probes use disposable PostgreSQL databases. Run the large
catalog probe on its own so it starts with the three demo restaurants. The default order flow reads the cart version
before payment and fetches a summary list. Use `CATALOG=full CART_CONFIRM=legacy` to repeat the older request mix.

## Infrastructure failures and multi-instance checkout

See the [resilience lab](../load-tests/resilience/README.md) for live exercises and the
[measurements](resilience.md) for the load model and limits of the evidence. The application tests
for the new controls include `HotItemAdmissionTests`, `StockPostgresIntegrationTests`,
`RefundGatewayCircuitTests`, `RefundExecutorTests` and `TwoLevelCacheTests`. CI runs the Python
acceptance tests without starting the fault lab. A passing Java build alone provides no failover timing.

## Useful Commands

| Task | Command |
| --- | --- |
| Start infrastructure | `cd backend && docker compose up -d` |
| Run backend tests | `cd backend && ./gradlew test -x buildFrontend -x syncFrontendBuild --no-daemon` |
| Install frontend dependencies (before any `bootRun` or `bootJar`, which build the frontend) | `cd frontend && npm ci` |
| Run backend with demo seed | `cd backend && FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo ./gradlew bootRun` |
| Run backend with H2 profile | `cd backend && SPRING_PROFILES_ACTIVE=h2 ./gradlew bootRun` |
| Run the after-sales demo on H2 | `cd backend && SPRING_PROFILES_ACTIVE=h2,demo ./gradlew bootRun` |
| Start frontend dev server | `cd frontend && npm start` |
| Type-check, lint and test frontend | `cd frontend && npm run typecheck && npm run lint && npm test` |
| Build frontend | `cd frontend && npm run build` |
| Build executable jar | `cd backend && ./gradlew bootJar --no-daemon` |
| Run load test | `k6 run load-tests/order-flow.js`, against a backend started with `SECURITY_RATE_LIMIT_ENABLED=false` (the `signup` and `login` buckets per IP and `payment-checkout` per user refuse it otherwise); `LOGIN=once` keeps a session per virtual user instead of a login in every iteration, and `RATE=<iterations per second>` starts iterations at a fixed rate instead of the closed loop (the script's header explains both) |
| Take a measured load-test run | `MODE=host JAR=backend/build/libs/OnlineOrder-0.0.1-SNAPSHOT.jar VUS=500 load-tests/bench/run.sh <label>` (the JVM on the host), or `MODE=pod IMAGE=<tag> VUS=200 RATE=30 LOGIN=once load-tests/bench/run.sh <label>` (one container with a pod's 2 CPUs and 1Gi), then `python3 load-tests/bench/summarize.py load-tests/bench/runs/<label>`; the script starts and removes its own PostgreSQL, Redis and Kafka (usage in its header) |
| Race buyers for one limited item | `BASE_URL=http://localhost:18080 STOCK=100 BUYERS=400 k6 run load-tests/stock-race.js`, against the stack of `load-tests/catalog-bench.compose.yml` (usage and options in the script's header) |
| Backend CI gates | `cd backend && ./gradlew test jacocoTestReport jacocoTestCoverageVerification spotbugsMain -x buildFrontend -x syncFrontendBuild --no-daemon` |
| One CI test shard (of 4); the shard is an input of `test`, so another shard or a full run after it runs again | `cd backend && ./gradlew test -PtestShard=2/4 -x buildFrontend -x syncFrontendBuild --no-daemon` |
| Demo with Docker only (http://localhost:8080) | `docker compose -f deploy/observability/docker-compose.yml --profile app up -d --build onlineorder` |
| Observability stack + app | `ONLINEORDER_SCRAPE_TARGETS=./prometheus/targets/compose docker compose -f deploy/observability/docker-compose.yml --profile app up -d --build` (Grafana on 3001) |
| Build the image | `docker build -t onlineorder:local .` |
| Render Kubernetes manifests | `kubectl kustomize deploy/k8s/overlays/staging` |
