# AGENTS.md

Rules that a change can break without noticing, and where the rest is written. A test or check in parentheses fails when its rule is broken; do not count on one for the others. `ArchitectureTests` sees class dependencies, not a table name in SQL, and quotes sentences of this file: change both together. README.md "Documentation" lists the document of each topic.

## Project Shape

- React frontend in `frontend/`, Spring Boot backend in `backend/`.
- Backend: Java 21, Spring Boot 4.2 (Spring Framework 7, Spring Security 7, Spring Kafka 4), Gradle wrapper, PostgreSQL 16, Redis, Kafka, Flyway, Testcontainers 2. JSON is Jackson 3 (`tools.jackson.*`; the annotations stay `com.fasterxml.jackson.annotation`). Apply `docs/spring-boot-4-migration.md` to code written against Spring Boot 3.
- Frontend: React 19, strict TypeScript 6.0 (typescript-eslint supports `<6.1`, so not TypeScript 7 yet), Vite 8, Vitest, ESLint, Prettier, no UI component library; Node as in `engines` of `frontend/package.json`. Layout and behaviour: `frontend/README.md`, `docs/frontend-workspaces.md`.

## Commands

```sh
(cd backend && docker compose up -d)     # PostgreSQL 5433, Redis 6379, Kafka 9092
(cd frontend && npm ci)                  # once, before any bootRun or bootJar: both build the frontend
(cd backend && ./gradlew test -x buildFrontend -x syncFrontendBuild --no-daemon)   # needs Docker
(cd backend && FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo ./gradlew bootRun)   # with the demo seed
(cd backend && SPRING_PROFILES_ACTIVE=h2 ./gradlew bootRun)   # no PostgreSQL or Kafka; Redis is still needed
(cd frontend && npm start)               # http://localhost:3000, proxies the backend on 8080
(cd frontend && npm run typecheck && npm run lint && npm test && npm run build)
```

- The backend's CI gates in one command, load tests, benchmarks and the fault lab: `docs/testing.md` "Useful Commands", the headers of the scripts in `load-tests/`, `load-tests/resilience/README.md`. The fault lab's opt-in controls stay out of the normal local stack.
- Tests with `@Testcontainers(disabledWithoutDocker = true)` skip without Docker: check that no test was skipped.
- Reset of a disposable local database: stop the backend, confirm that nothing in it must be kept, then recreate the `onlineorder` database or remove only the volume `backend_onlineorder-pg16-local` (the PostgreSQL 15 volumes, named without `16`, stay until the owner removes them). Sessions in Redis survive it and answer from the customer id they remember for up to 5 minutes: sign out and in again (a login sent with the old cookie keeps the id), or delete the `onlineorder:session:v2:*` keys.

## Testing

- Write a race test on PostgreSQL with `PostgresRowLocks`, not with thread timing: it holds the contested row, queues the two commands behind it in a chosen order and releases it. Run both serial orders. Nothing else in the database may wait for a lock meanwhile (background jobs off), and the queued commands must get the row within the pool's `lock_timeout` (3000 ms).
- `backend/src/test/resources/config/application.yml` turns Kafka, the outbox publisher, the cleanup and partition jobs, the rate limits and the Redis cache off for every test: a test class names only the ones it turns on (`spring.cache.type=redis`; Kafka and the publisher are two switches).
- Test classes run in parallel JVMs, and those with the same settings share one Spring context and, on H2, one database: a test looks only at its own rows, compares meters before and after, and depends on no other class. One that changes what others read closes its context with `@DirtiesContext`. A latency budget leaves room for 2-4 suites at once.
- Kafka container test classes carry `@DirtiesContext`; a new fulfilment or after-sales one extends `FulfilmentContainerTestSupport`.
- Trace ids in a test need `@AutoConfigureTracing`, the Prometheus endpoint `@AutoConfigureMetrics`.
- Checkout, cart mutation, order status changes, outbox publishing, idempotency, DLT replay, merchant commands, timeouts, dispatch assignment, delivery completion, after-sales steps and refund execution are correctness-sensitive: update focused tests when changing them (`docs/testing.md` lists what the suites cover).

## Frontend

- Backend JSON is `unknown` until a decoder of `src/api/dto.ts` has read it. A new endpoint gets a DTO interface plus decoder there, with the backend record's snake_case names (a nullable Java field is `T | null`: the backend omits nulls), and a line in the `calls` list of `src/api/client.test.ts`, which checks that `src/api/proxyPaths.ts` covers its path.
- The decoders fail on a status, kind, action or actor type missing from the constant lists in `dto.ts`, so a new backend value ships after the frontend that knows it.
- A retry of the same add to the cart, checkout, cancel, status change, after-sales command or arbitration reuses its `Idempotency-Key`, also after a workspace switch; another payload gets a new one, and success drops it (`src/App.test.tsx`, `src/Workspaces.test.tsx`; another payload of the add and of the arbitration: `CartConflictDialog.test.tsx`, `AdminConsole.test.tsx`; the drop: only for the status change).
- Every cart write and the checkout send `expected_cart_id` (a decimal string) and `expected_cart_version`. Run a cart command through `exclusive` in `useCart`: two in flight echo the same version, and the later one gets `409 CART_CHANGED`. Meanwhile the cart buttons are only `aria-disabled`, since a browser takes the keyboard focus from a button that becomes `disabled`; `ignoreHeldEnter` around them keeps a held key from repeating the command after every answer. `ignoreStrayClick` around the whole page (`App.tsx`) drops the later clicks of a double or triple click that land on another button than the first.
- Store a card's failed command with `commandFailure` and show it with `failureCopy` (`src/lib/commandFailure.ts`), never as a plain string: the command may have gone through although its answer was lost, and then the error must go. Where the state can come back (a switch, a refund that fails again), the hook drops the stored failure instead.
- Drop responses of superseded requests through `useLatestRequest`. The consoles' polled lists and the customer's after-sales overview go through `useLiveResource`, whose `reload()` owes one more read instead of dropping the one in flight; `useNotifications` repeats that rule by hand, so change both. A push signal carries no data: it only triggers that reload (`signalTopic` of `usePolling`).
- `request()` in `src/api/client.ts` gives up after 60 s unless the caller passes a signal. Do not join signals with `AbortSignal.any`, which the oldest browsers of the build target lack.
- The Orders panel of the ordering page stays mounted, hidden, while another tab is open, so a half-written refund request survives: nothing in it may poll or announce by itself.
- Currencies are decoded with `fieldsOf().currency`, amounts shown with `formatMoney` and multiplied with `lineTotal`, orders named with `orderLabel`.
- The UI tests run against the in-memory backend in `src/test/` (`fakeBackend.ts`, `fakeFulfilment.ts`, `fakeAdmin.ts`, `fakeAfterSales.ts`): keep it in step with the backend. It writes timestamps with `backendTimestamp`. `fakeAfterSales.ts` copies the after-sales transitions, the 409 codes and messages word for word, the deadlines and the idempotent replays; a change of a list ADR 0003 names publishes its topic there too.

## Database and Schema

- Schema changes are versioned Flyway migrations in `backend/src/main/resources/db/migration`; demo seed changes go to `db/demo`, non-destructive. Operator SQL lives in `db/ops`, which Flyway never runs.
- DDL that H2 cannot run (partial and expression indexes) goes in a versioned Java migration under `backend/src/main/java/db/migration` that only records its version on other databases; pattern: `V3__Add_outbox_unpublished_index`. Never use `CREATE INDEX CONCURRENTLY` in a migration: it waits for the transaction Flyway holds open and never finishes. For a large table, let the migration skip an existing index and build it before the deploy (docs/operations.md section 17, V18).
- On PostgreSQL `audit_log`, `order_status_history` and `processed_events` are partitioned by month: no unique constraint spans the partitions, so never rely on one there, and filter on the partition column where you can. A new high-volume append-only table follows the same pattern (a Java migration, `PartitionedTable`, the maintenance job; docs/operations.md section 9).
- Sharding is designed but deferred (`docs/adr/0001-order-sharding.md`, shard key `customer_id`). Do not make it harder: no new foreign keys from order-domain tables to the catalog, identity or module tables, no new synchronous seams between modules, and order-scoped data keeps a way to reach `customer_id`.
- Never wait on a remote call, a sleep or a queue inside a transaction (`DATABASE_IDLE_IN_TRANSACTION_TIMEOUT_MS`, 60 s, ends one that sends nothing).
- Read replicas (docs/operations.md section 11): a read path opts in with `@Transactional(readOnly = true)` on a service method, or `ReadOnlyTransactions.read(...)` inside a `@Cacheable` method or after a check that must read the primary. Never put writes, `FOR UPDATE`, idempotency checks, outbox claims or an authorization check whose staleness matters (the merchant and rider active flag) in a read-only transaction. Statements outside a transaction and Spring Data's own repository transactions use the primary, so annotate the service method. Derive a staleness allowance from `ReplicaRoutingProperties.maxStaleness()`.

## Orders, Cart, Stock, Money

- State machines (ADR 0002): the order, delivery, after-sales case and refund lifecycles are each one `DEFINITION` from `StateMachine.builder(...)`; change a declaration and its table test together. `decide(current, trigger, actor, context)` is pure (no IO; order: actor, alreadyDoneWhen, from-state, guards). (`ArchitectureTests`) Pass the trigger of the command, never infer it from the actor.
- Write path of a transition: lock the row (`FOR UPDATE`, or a `SKIP LOCKED` claim, which never waits), read `now` after a `FOR UPDATE` when a guard reads time, decide, then write with a compare-and-set on the state (and version) read, checked with `CompareAndSet.expectOneRow` (a refund is saved under its `@Version` instead).
- Every order status change goes through `OrderService`'s guarded transition, which writes the `order_status_history` row and `orders.updated_at` in the same transaction; never update `orders.status` elsewhere.
- A new privileged admin action, or a staff change to an account or delivery, calls `AuditLogService.record(...)` from the transactional service method that applies it (propagation `MANDATORY`), only when something changed, never with a password in the details, and gets a name in `AuditActions`.
- `orders.order_no` is the public number: a JSON string (`@JsonFormat(shape = STRING)`; it exceeds 2^53). Customer-facing UI shows it, never the internal `id`, which stays the key of every table and path. A path that creates or rewrites a `merchant_orders` or `deliveries` row stores it from an event that carries it, fills a missing one from any later event, stale ones included, and never replaces one. Every instance needs its own worker id (`app.ids.worker-id-source`, `APP_IDS_WORKER_ID`).
- Cart (docs/cart-confirmation.md): advance `cart_version` once per effective edit under the cart lock. Under the lock check the authenticated cart's identity, then a matching successful replay, then the version (`409 CART_CHANGED`). `POST /cart` and the item `PUT`/`DELETE` return the changed cart, built under the same lock.
- Stock (docs/correctness.md "Stock"): `menu_items.stock_remaining` (NULL = unlimited) and `order_history_items.stock_reserved` stay out of the entity records and the catalog DTOs; only `@Query` methods of `MenuItemRepository` and `OrderHistoryItemRepository` touch them, and only the admin's `MenuItemStockDto` shows stock.
- Stock is taken only by `StockService.reserve`, the last step of `CartService.checkoutInternal` (right after the idempotency record is marked succeeded), with the conditional `UPDATE ... WHERE stock_remaining >= :quantity` in ascending menu item id. Every other buyer of the item waits for that row: add no statement and no other work between `reserve` and the commit (`AfterCommit` runs the counter and the log line). Never lock a `menu_items` row with `SELECT ... FOR UPDATE`, and keep those rows last in every transaction's lock order.
- Stock is given back only in `OrderService.applyTransition`, on a move into `CANCELLED` unless the order was picked up, from the lines `stock_reserved` marks (`AbstractStockIntegrationTests` has the cases).
- Money (docs/correctness.md "Money and currency"): every amount is `NUMERIC(12,2)` with a non-negative check and an ISO 4217 `currency CHAR(3)` next to it; a new money field in a response gets a sibling `currency`; a new currency is a migration (steps: docs/operations.md section 10); migrations never round amounts. Java computes and compares with `io.github.luc1ferxx.foodbank.money.Money` only, never `double`/`float`, SQL casts to them or `BigDecimal.equals`. Bound a decimal request field with `@DecimalMax` or a `compareTo` range check before `stripTrailingZeros` or `setScale`, never with `@Digits` alone (1e2147483647 wraps its int).
- Backend timestamps are UTC `LocalDateTime`s, written to JSON without an offset.
- Catalog cache (docs/correctness.md "Catalog Caching"): cached values are the `Catalog*Dto` records; bump the key version in `CatalogCaches` when one changes shape. Catalog writes evict through `CatalogCacheInvalidator` (after commit), never by writing into the cache.
- No screen reads `GET /restaurants/menu` or `GET /merchant/orders` any more; both stay for older clients.

## Requests, Sessions, Threads

- Sessions are JDK-serialized under a versioned namespace (suffix `:v2`). Pods of two releases share them during a rollout: store nothing but JDK types in one, and bump the suffix when `RedisSessionFormatTests.storedSession_shouldKeepTheFormatOfItsNamespaceVersion` fails after a dependency upgrade. A session change made on an async dispatch is never saved (`spring.session.servlet.filter-dispatcher-types`). Read the cookie's name from `server.servlet.session.cookie.name`; a test of its attributes needs a real server (`SessionCookiePrefixTests` is one).
- An endpoint that needs only the caller's customer id, for its own request, calls `CustomerService.getCustomerIdByEmail(principal.getName())`, which trusts the id kept in the session for 5 minutes; `getCustomerByEmail` is for the whole row or for what is kept longer than the request (`PushStreamService.open`). A new path that changes a login's email or deletes a customer must remove both id attributes from that login's sessions.
- Public reads (the page, `/static/**`, the catalog) look no session up: code on those paths must not ask for the session or the principal (`WebConfigIntegrationTests`; add a new public path to its list).
- `RequestTraceFilter` takes a `DataAccessException` that reaches it unwrapped, without a `SQLException` as its cause, for Redis failing the session filter and answers `503`: a servlet filter that can let one escape for another reason answers it itself.
- A new write endpoint gets a rule in `RateLimitingFilter.resolveRule` with a bucket of a sibling endpoint's size under its own name (commands of one kind share one), its line in `RateLimitedRouteMappingTests` (which fails on a write mapping no rule covers) and a row in the bucket table of docs/correctness.md.
- JSON input records use boxed component types (`JsonInputTypesTests` finds request bodies itself; add a type read from Kafka, Redis or a stored column to its list). The mapper rejects a fraction, even `5.0`, for an integer component, so events and stored JSON keep writing whole numbers; it reads no document over 1 MiB, events and stored JSON included. Code that lists roles from `getAuthorities()` keeps only `ROLE_*` (Spring Security 7 adds `FACTOR_PASSWORD`).
- Requests run on JDK 21 virtual threads with as many carriers as CPUs, 2 in a pod (docs/operations.md section 16). On a request path do not block (I/O, a sleep, `Object.wait`, a contended lock) while holding a monitor: `ReentrantLock` instead of `synchronized`, and no blocking work in a mapping function of `ConcurrentHashMap.compute*` or a Caffeine synchronous loader (`TwoLevelCache.get` shows the `AsyncCache` pattern). Do not compute for long there either.
- Hash and check passwords only through the `PasswordEncoder` bean (`security.OffCarrierPasswordEncoder`), never inside a transaction (`createStaffLogin` is the one known exception). `ApiExceptionHandler` answers its `PasswordHashingBusyException` with `503`; code in the security filter chain must answer it itself, like the login in `AppConfig`.
- Never register another `TaskScheduler` bean (`AfterSalesDemoProfileTests`, `FulfilmentFlowContainerTests`) or an `Executor` bean: Spring Boot would back off its own scheduler and executors. New background work gets a platform executor of its own. `spring.threads.virtual.enabled` stays unset.
- Push signals (ADR 0003, docs/push-signals.md): a writer that changes a pushed list calls `PushSignals.publish(recipient, topic)` inside its transaction, only when it changed a row, with that row's recipient. The push package reads no order-domain or module table; recipients come from the writers, and the stream resolves its own at connect through `MerchantAccountService`/`RiderService`. (`ArchitectureTests`)

## Order Fulfilment Modules

- Modules talk through events, plus one synchronous seam, `OrderLifecycleCommands` (implemented by `OrderService`); never read or write another module's tables. The timeout module must not read merchant tables. (`ArchitectureTests`; docs/fulfilment.md)
- Every new consumer has its own consumer group, uses `orderEventKafkaListenerContainerFactory`, and is idempotent (`ProcessedEventService.markIfUnseen` in the same transaction plus a unique key). It must also stay correct when a replayed dead letter arrives after later events of the same order (docs/fulfilment.md "Out-of-order events").
- Every merchant and rider request re-checks the active flag (403): keep that check in any new merchant or rider endpoint. A rider only reaches their own deliveries (another rider's is 404).

## After-Sales Module

docs/after-sales.md; design in ADR 0002 (where it and the code differ, the code is right).

- Package `service` (and `model`) must not import `aftersales`. The order module owns the interfaces and `aftersales` implements them: `service.CancellationRefunds`, `service.AfterSalesMerchantCommands`. The merchant module reads cases only from its projection `merchant_after_sales_cases` and answers only through `decideAfterSalesCase`. (`ArchitectureTests`)
- `AfterSalesTransitions` is the only writer of `after_sales_cases.status` and the only place that inserts a refund, in the caller's transaction (propagation `MANDATORY`). A refund's status changes only as `RefundStateMachine` decides, under the row's `@Version`; the only other write is the back-off of a failed claim (`RefundRepository.backOffPending` / `backOffExpiredLease`), which keeps the status and attempts and does not bump the version.
- An order gets a second request only after the first was withdrawn while `PENDING_MERCHANT` or `COUNTER_OFFERED`, so at most one case of it reaches `REFUNDING`. The rule stands in `AfterSalesCustomerService.REQUEST_AGAIN_AFTER_WITHDRAWAL_FROM` and the SQL of `OrderRepository.findPageOpenToAfterSales` (`AfterSalesCustomerServiceTests` compares the two), and in the frontend's `AfterSalesCaseView.tsx` and `fakeAfterSales.ts`, which nothing compares with the backend: change them together.
- The share a cancel refunds stands in `OrderCancellationRefunds`, in `OrderNotificationService.pickedUpRefundNote` (the amount the customer is told) and in the fake's `openCancellationRefund`: change them together.
- The settings are listed only in docs/after-sales.md, the metrics only in docs/operations.md section 12.
- Customer commands and the arbitration go through `IdempotentRequests` (an open's scope is the order). A `RefundGateway` must be idempotent per `gateway_key`.

## Event Contracts and Ordering

- A published schema `event-schemas/<topic>/<event_type>/v<N>.json` never changes; docs/correctness.md "Event contracts" has the steps for a new version. A new event type also gets a constant in `FulfilmentEvents`. Payload records live in `messaging` and never reuse REST DTOs.
- New events go through `OrderEventOutboxService.enqueueEvent(topic, key, envelope)` inside the producing transaction. It assigns the aggregate's next sequence: never derive one from the outbox, whose rows are deleted. A hand-written outbox `INSERT` has no trace context and no sequence.
- Consumers of the event topics read every record with `EventContracts.read(topic, payload, type)`, never `objectMapper.readValue`. One that keeps per-aggregate state calls `EventSequenceTracker.advance(consumerName, event)` after its `processed_events` mark and only for event types it applies; on false only facts no later event carries are merged.
- An outbox outcome write changes a row only while it is `PROCESSING` under its own `claim_token`.

## Observability and Delivery

- Never use `management.observations.enable` to turn off an observation whose instrumentation opens a scope around other work: the scope still opens, without a span, and the work inside leaves the trace (`OutboxKafkaTraceContinuityTests`). A panel or alert on another Kafka client meter adds its key to `management.metrics.enable` and a probe to `MetricsConfigurationTests`; nothing compares the dashboards and alerts with the keys.
- A table whose rows wait for a poller until a due time gets a branch in `OverdueWorkMonitor`'s query, served by an index on that time, so that a stopped poller raises `OnlineOrderDeadlinesOverdue`. A row that no longer waits is deleted or has that time cleared, or the alert never stops.
- Connection budget: a change to an HPA maximum, `DATABASE_POOL_MAX_SIZE` or `DATABASE_REPLICA_POOL_MAX_SIZE` keeps `(maxReplicas + 2) x (pool + 1 with read replicas)` within the database's `max_connections` less its 3 superuser slots, with room for operators, and updates the table in docs/operations.md section 4.
- Keep the two Dockerfiles in step: the heap at 55% of the memory limit (the JVM takes about 370 MiB besides it) and `apt-get update --error-on=any && apt-get upgrade` at the start of the runtime stage. Only `.github/workflows/docker-quick-start.yml` builds the root `Dockerfile`, every Monday and for a pull request that changes a file in its `paths`: a new file the image build needs goes there, the sources aside.
- The main Ingress buffers responses: an endpoint that streams its answer sends `X-Accel-Buffering: no` or gets its path on the push stream's Ingress, `onlineorder-events`.
- CI: docs/operations.md section 5 has the rules for a new job (Gradle cache, `resolveCiDependencies`, timeout, retention). Recheck the internal retry properties in `backend/gradle.properties` after a Gradle upgrade.
- The `config-lint` job of `.github/workflows/ci.yml` has the commands that check `deploy/`, the compose files and the workflows.
