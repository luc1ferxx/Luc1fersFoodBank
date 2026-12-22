# Operations

How OnlineOrder is observed, packaged, deployed and gated. Paths are relative to the repository root.

| Topic | Where |
| --- | --- |
| Tracing, logs, metrics | `backend/src/main/java/io/github/luc1ferxx/foodbank/observability/`, `application.yml` (`management.*`) |
| Local observability stack | `deploy/observability/` |
| Dashboards and alert rules | `deploy/observability/grafana/dashboards/`, `deploy/observability/prometheus/alerts.yml` |
| Kubernetes | `deploy/k8s/` (kustomize base + `staging` and `prod` overlays) |
| Read replicas (read/write splitting) | `backend/src/main/java/io/github/luc1ferxx/foodbank/datasource/`, section 11 |
| Image, heap dumps, runbook for out of memory, high CPU and deadlocks | `backend/Dockerfile`, `Dockerfile`, section 3 |
| Time zone (the server runs in UTC) | `OnlineOrderApplication.main`, section 3 |
| CI and CD | `.github/workflows/`, `.trivyignore` |
| Event contracts, per-aggregate order | section 8 |
| Partitions, order numbers, worker ids | section 9; the sharding plan in `docs/adr/0001-order-sharding.md` |
| Money and currencies | section 10 |
| After-sales refunds (runbook, V12 rollout, poller) | `backend/src/main/java/io/github/luc1ferxx/foodbank/aftersales/`, section 12 |
| Push signals (SSE stream, Redis channel, ingress) | `backend/src/main/java/io/github/luc1ferxx/foodbank/push/`, section 13 |
| Menu item stock (V15 rollout) | `backend/src/main/java/io/github/luc1ferxx/foodbank/service/StockService.java`, section 14 |
| Login lookups (V16 rollout) | `backend/src/main/java/db/migration/V16__Add_lower_email_indexes.java`, section 15 |
| Request and listener threads, the database pool, virtual threads | `VirtualThreadsConfig`, `application.yml` (`server.tomcat`, `spring.datasource.hikari`), section 16 |
| Restoring the database while Kafka and Redis are ahead of it | section 19 |

## 1. Telemetry in the application

### Traces

Micrometer Tracing with the OpenTelemetry bridge. W3C `traceparent` is read from incoming requests and written to
outgoing Kafka records.

- Every HTTP request gets a server span. The `X-Trace-Id` response header and the `trace_id` of error bodies carry
  that span's OpenTelemetry trace id. Clients join an existing trace by sending `traceparent`; a client-supplied
  `X-Trace-Id` is no longer echoed while tracing is on (it still is if tracing is switched off).
- Kafka: observation is enabled on every `KafkaTemplate` and every listener container factory (Boot's own, the
  order-event factory, the dead-letter factory and any added later, through `TracingConfig`). Producer spans inject
  `traceparent` into the record headers; consumer spans continue it.
- Outbox: the outbox table used to cut every trace in two. `outbox_events.trace_parent` (migration V6) stores the
  W3C traceparent of the span that inserted the row. `OutboxTraceContextCallback` (a Spring Data JDBC
  `BeforeConvertCallback`) fills it for every new `OutboxEventEntity` saved through `OutboxEventRepository`, whatever
  the aggregate type. The publisher sends each event inside an `onlineorder.outbox.relay` span that is a child of the
  stored context, so one trace reads:

  ```text
  http post /payments/checkout -> <topic> outbox relay -> <topic> send -> <topic> process -> consumer work
  ```

  Rows written before V6, or written outside a traced request, have no context and start a new trace. Rows inserted
  with a hand-written `INSERT` bypass the callback; insert through the repository instead. V6 only adds a nullable
  column and does not depend on V5; a database that applied V6 before V5 existed (a branch merged ahead of the one
  owning V5) fails Flyway validation once V5 arrives: start once with `SPRING_FLYWAY_OUT_OF_ORDER=true`, or recreate
  a disposable local database.
- Tracing never changes whether or how often the publisher sends an event: failures to start, scope or end a relay
  span are logged at debug level and the event is sent anyway. KafkaTemplate's own send observation belongs to
  spring-kafka; an observation handler that throws inside it fails that send like a broker error would.
- The outbox poller's own scheduled-run spans (twice a second, nothing under them) are not exported; its
  `tasks.scheduled.execution` timer is kept.
- Relay spans carry `outbox.event_id`, `outbox.aggregate_type` and `outbox.aggregate_id`, so Tempo can find the trace
  of an order: `{ span.outbox.aggregate_id = "42" }`.
- Redis: every Lettuce command is a `CLIENT` span (`db.system=redis`) of the request that issued it (new in Spring
  Boot 4). An authenticated `GET /cart` exports 5 spans: its server span and `exists`, `hgetall`, `hmset` and
  `pexpireat` for the session (Spring Security's per-request observations, four more spans, are off: "Metrics and the
  management port" below); a catalog read that misses the local L1 adds the Redis cache read, a rate-limited request
  the token-bucket script. Plan Tempo storage for that (staging samples everything, prod 10%). To drop them, set
  `MANAGEMENT_OBSERVATIONS_ENABLE_LETTUCE=false`; that also removes the `lettuce_seconds` timer, which no dashboard
  or alert reads (since Spring Boot 4.2 observations register no `*_active_seconds` long task timers).

Sampling (`TRACING_SAMPLING_PROBABILITY`, default 0.1) decides which new traces are recorded; downstream spans
follow the caller's decision. Trace ids exist for unsampled requests too, so in prod the trace id of an error finds
the request's log lines every time but its trace in Tempo about one time in ten (staging and the observability stack
record every trace). The sampler follows a caller's decision too (`management.opentelemetry.tracing.sampler`,
`parent-based-trace-id-ratio` by default): a reproduction sent with `traceparent: 00-<32 hex digits>-<16 hex
digits>-01` is always recorded, and any caller can as well ask for every trace or none of its own, which
`trace-id-ratio` would ignore. Keeping the trace of every error takes recording every trace (1.0, ten times the
spans) and a collector that keeps only some of them, such as the OpenTelemetry Collector's `tail_sampling`
processor, which is not part of this repository. Spans are exported over OTLP/HTTP only when
`TRACING_EXPORT_ENABLED=true`; local runs and tests never export (`OutboxKafkaTraceContinuityTests` uses an in-memory
exporter). In Spring Boot 4 terms that is `management.tracing.export.otlp.enabled`, with the endpoint in
`management.opentelemetry.tracing.export.otlp.endpoint` (`OTEL_EXPORTER_OTLP_TRACES_ENDPOINT`). Do not set
`management.tracing.export.enabled=false` to stop exporting: it also switches W3C propagation off.

### Logs

Console logs are logstash JSON (`LOG_STRUCTURED_FORMAT_CONSOLE`). Every line written inside a span carries `traceId`
and `spanId`, so a trace id from `X-Trace-Id` finds the request's log lines and the asynchronous work it caused: the
Kafka listeners, and the outbox publisher's per-event lines ("Failed to publish outbox event ..."), which are written
with the event's relay span in scope. The publisher's run-level lines (backoff, resume) cover many events at once and
carry the trace id of the scheduled run, whose spans are not exported.

A response whose client went away while it was written (a console's read aborted by a filter change, a command or a
reload once it ran 30 s, a closed tab) logs
one DEBUG line from `ApiExceptionHandler` ("Client went away while the response was written: GET /merchant/orders:
...", with the matched route template, never the raw URI) instead of `DefaultHandlerExceptionResolver`'s WARN
"Ignoring exception, response committed already"; the
request still counts in `http_server_requests`, with the status the response already carried and `exception="none"`
(the observation filter tags only an exception that escaped the dispatcher or was sent through `sendError`).

An exception that no handler answered (a bug, or a failure in a filter after the tracing ones) is logged once at ERROR
by `RequestTraceFilter`, with its stack trace and the request's `traceId`
("Unhandled exception in GET /orders/{orderId}/history", with the matched route template, or `?` when no handler was
matched), and the response is the container's `500` ([docs/api.md](api.md)). Tomcat then logs the same stack trace
again ("Servlet.service() for servlet [dispatcherServlet] ... threw exception") without a trace id, because the
observation filter has closed the request's scope by then; search for the first line. A client that went away is
not logged there, nor is a request Tomcat rejects itself, a body or parameters it cannot read (`BadRequestException`,
`InvalidParameterException`): Tomcat answers it `400`, or `413` for a form over its size limit, and logs it at DEBUG
only.

A request whose session Redis cannot read or save (it is down, slower than `REDIS_TIMEOUT` (500 ms) or answers with an
error) fails in Spring Session's filter. `RequestTraceFilter` answers it `503 SERVICE_UNAVAILABLE` with
`Retry-After: 1` and logs one WARN line without a stack trace ("Session store unavailable, answered 503: GET ?:
io.lettuce.core.RedisCommandTimeoutException: ..."). The route is `?` when no handler had run: the session could not be
read, or the request was a login or a logout. A route template there means that only the save after the handler failed,
so what the request wrote stands, although its answer was dropped. One or two WARN lines with a stack trace, from
`ApiExceptionHandler` or Spring MVC, come before it when the save failed while the answer was being sent (an error
answer, a body over 8 KB, the start of a push stream); after a timeout one of them may read "Database busy". When part of
the answer had already left, the request ends with the ERROR line above instead.

A request whose statement waited longer than `lock_timeout` (3 s) for a lock, lost a deadlock, was cancelled on a
read replica by a recovery conflict (section 11) or ran past `statement_timeout` (10 s) answers
`503 SERVICE_UNAVAILABLE` with `Retry-After: 1` (its transaction rolled back) and
logs one WARN line from `ApiExceptionHandler` ("Database busy, answered 503: POST /payments/checkout:
org.springframework.dao.CannotAcquireLockException: ...", with the matched route template), which tells it from the
503 of a saturated pool (`OnlineOrderHikariConnectionTimeouts`). A login's account lookup and its update of the
account (`last_login_at`, or the failed attempts) run in the security filter chain (`AppConfig`), which
`ApiExceptionHandler` does not reach; it answers and logs the same ("... POST /login: ..."), and so it does when the
lookup or the update gets no pooled connection within `connection-timeout` (2 s): the same `503` with `Retry-After`,
and a WARN line that names the pool's exception (`CannotGetJdbcConnectionException` from the lookup,
`CannotCreateTransactionException` from the update; with read replicas on, as in staging and prod,
`TransientDataAccessResourceException` from both, followed by the statement and Hikari's "Connection is not
available" message, because the lazy proxy of section 11 defers the physical connection to the first statement), where
the API's 503 of a saturated pool has neither. A right
password records its login inside the authentication, before Spring Security saves the signed-in session, so a busy
database fails that login as a whole: right and wrong passwords then get the same `503`, no session and no failed
attempt, and the answer says nothing about the password (pods of the previous release still tell them apart, section
15). Every failed login whose lookup answered makes the update, a locked or disabled account's too, so those get the
same `503` instead of standing out with a `401` at once; while a lock runs, the update changes neither its count nor
its end. Only a missing or blank username and one that still holds U+0000 once trimmed, which no account can have
(PostgreSQL refuses the NUL in text), make no update; the NUL one makes no lookup either. A lookup that times out or
gets no connection also logs Spring Security's own ERROR line with its stack trace ("An internal error occurred while
trying to authenticate the user."); keep that logger as it is, since it reports real faults too. A Kafka listener
whose transaction fails that way retries the record as a transient failure for up to
`KAFKA_LISTENER_TRANSIENT_RETRY_TIMEOUT` (5m) before dead-lettering it.

A client that vanished in the middle of a transaction (a pod on a lost node, a cut network path) holds that
transaction's locks, and the requests that need them get these `503`s, until PostgreSQL ends its session:
`DATABASE_IDLE_IN_TRANSACTION_TIMEOUT_MS` (60 s) after its last statement ended, or about 2 minutes after the server
last sent it data if the server was still sending it a result (`tcp_user_timeout`; section 4, "Environment"). Until
then `pg_stat_activity` shows the holder as `idle in transaction` (`active` in the second case).

A login, a signup or an admin's new staff login that finds every password-hash thread busy and their queue full
(section 16, "Request threads: virtual threads") answers the same `503 SERVICE_UNAVAILABLE` with `Retry-After: 1` and
logs one WARN line of its own: from `ApiExceptionHandler` for `POST /signup`, `POST /admin/merchants` and
`POST /admin/riders` ("Password hashing busy, answered 503: POST /signup:
io.github.luc1ferxx.foodbank.exception.PasswordHashingBusyException: ...", with the matched route template), and from
`AppConfig` for the login ("... POST /login: ..."). The password was not judged and nothing was written. A signup
creates no account. A login gets no session, counts no failed attempt and makes no update at all, with a right or a
wrong password, for a known and an unknown email, and for a locked or disabled account too: Spring Security checks
such an account's password as well before it refuses the login, and the refused check ends the login first. On an
application that starts into a burst of logins the first login gets it too, whatever its email: Spring Security
hashes a dummy password at its first login, before it looks the account up.

A catalog read whose cache miss fails to load from the database (no pooled connection, a timeout) also logs that
failure once at WARN, however many requests waited on the load: Caffeine's "Exception thrown during asynchronous load"
(logger `com.github.benmanes.caffeine.cache.LocalAsyncCache`) with the stack trace (docs/correctness.md "Catalog
Caching"). Apart from the login's (above) and a catalog miss's, the API's `503`s on a saturated pool leave no log line:
`ApiExceptionHandler` answers them without one.

A pod that starts while no Kafka broker accepts connections takes about 44 s to start: KafkaAdmin's topic set-up
waits for its 30 s operation timeout, logs "Could not configure topics" once, and waits 10 s more while it closes its
admin client. Meanwhile the Kafka admin client logs every rebootstrap at INFO, about 2,000 lines a second, so
`org.apache.kafka.clients.admin.internals.AdminMetadataManager` logs at WARN only: such a start wrote 92,523 lines
(39.7 MB) before its "Started" line and writes 511 (0.3 MB) now (measured on 2026-12-11 with a bootstrap address that
refuses connections). After the start the consumers log about 125 lines a second until a broker answers,
`NetworkClient`'s connection warnings and `Metadata`'s rebootstraps, as before.

### Metrics and the management port

`MANAGEMENT_SERVER_PORT=8081` (set by the Kubernetes ConfigMap and the `app` profile of `deploy/observability`; the
image itself does not set it) moves the actuator to its own port:

| Port | Serves | Access |
| --- | --- | --- |
| 8080 | API, UI | `/actuator/**` is not served here |
| 8081 | `/actuator/health/{liveness,readiness}`, `/actuator/prometheus`, `/actuator/metrics`, `/actuator/info` | no session needed; reachable only inside the cluster (not in the Service, the Ingress or the public network) |

Without the variable (local `bootRun`, tests, a plain `docker run` of the image) the actuator stays on 8080 and
everything but `health` and `info` needs `ROLE_ADMIN`, as before. The k6 script checks `/actuator/health` on
`BASE_URL`; against a deployment with the management port, pass `MANAGEMENT_URL` too (for example
`MANAGEMENT_URL=http://localhost:8081`).

Application metrics on top of Spring Boot's (HTTP, Hikari, Tomcat, JVM, the Kafka consumer lag):

| Metric (Prometheus name) | Meaning |
| --- | --- |
| `onlineorder_outbox_oldest_pending_age_seconds` | Age of the oldest PENDING/PROCESSING outbox event at the last read (below), 0 when none. One index entry of the V3 partial index per read |
| `onlineorder_outbox_backlog`, `onlineorder_outbox_events{status}`, `onlineorder_outbox_failed` | Outbox rows by status: `pending`, `processing`, `failed` and `abandoned` (FAILED events an operator gave up on, section 8). There is no `published` series: counting the published rows read most of the table on every scrape |
| `onlineorder_outbox_publish_total{result}` | Publisher results |
| `onlineorder_outbox_blocked_aggregates`, `onlineorder_outbox_blocked_events` | Aggregates (orders, deliveries) whose later events wait behind a FAILED event of theirs, and those events (section 8) |
| `onlineorder_events_schema_violations_total{side,topic,event_type}` | Events that broke their published schema: `producer` (transaction rolled back, a bug) or `consumer` (dead-lettered without retries) |
| `onlineorder_events_stale_skipped_total{consumer,event_type}` | Events a consumer skipped because it already applied a later event of the same order |
| `onlineorder_outbox_relay_seconds` | Time from relay start until the publisher has the Kafka acknowledgement or the failure |
| `onlineorder_dead_letter_stored_total`, `onlineorder_dead_letter_events{replay_status}`, `onlineorder_dead_letter_replay_total` | Dead letters |
| `onlineorder_checkout_requests_total{result}` | Checkout results: a `success` is counted once the checkout has committed, a `failure` when it throws, before its rollback |
| `onlineorder_partitions_future{table}`, `onlineorder_partitions_count{table}`, `onlineorder_partitions_oldest_age_seconds{table}`, `onlineorder_partitions_default_rows{table}` | Monthly partitions (section 9): partitions past the current month, all range partitions, how far back the oldest starts, rows in the default partition (up to 10,001). Read from the catalog at most every 30 s; NaN on H2 |
| `onlineorder_partitions_created_total{table}`, `onlineorder_partitions_dropped_total{table}`, `onlineorder_partitions_maintenance_failures_total{table}` | Partition maintenance job |
| `onlineorder_ids_worker_id`, `onlineorder_ids_clock_backward_total{outcome}`, `onlineorder_ids_lease_lost_total` | Snowflake order numbers (section 9): the worker id in use (-1 without a lease), clock steps back waited out or refused, leases taken over |
| `onlineorder_db_routing_reads_total{target,reason}`, `onlineorder_db_replica_lag_seconds{replica}`, `onlineorder_db_replica_routable{replica}` | Read replicas (only with `DATABASE_REPLICA_URLS`; section 11) |
| `onlineorder_aftersales_*` | After-sales refunds, deadlines, case steps and merchant answers: section 12 has the list |
| `onlineorder_deadlines_oldest_overdue_age_seconds` | How long the oldest due refund, after-sales deadline or order deadline has waited for its poller, 0 when none is past due (section 12) |
| `onlineorder_security_rate_limit_rejected_total{route}`, `onlineorder_security_rate_limit_store_failure_total{route}` | Requests refused with `429 RATE_LIMITED` per bucket, and requests let through unchecked because the bucket check failed in Redis (fail open; `OnlineOrderRateLimiterFailingOpen`) |
| `onlineorder_push_streams`, `onlineorder_push_signals_total{topic}`, `onlineorder_push_deliveries_total{topic}`, `onlineorder_push_publish_failures_total`, `onlineorder_push_subscribed` | Push signals (section 13): open streams on the instance, signals published after a commit, signals written to a stream, signals that could not be handed on, 1 while the instance receives the channel's messages (its own probe comes back) |

The outbox gauges (`onlineorder_outbox_events`, `_backlog`, `_failed`, `_oldest_pending_age_seconds`,
`_blocked_aggregates`, `_blocked_events`) and the dead-letter gauges (`onlineorder_dead_letter_events` and the total)
are read from the primary every 15 seconds by a scheduled job (`OperationalMetricsBinder`, 11 statements), off the
scrape path, so they are up to 15 s old. They read NaN before the first read and while the database cannot be read; a
failed read logs one WARN line ("Could not read the outbox and dead-letter counts ..."). Each scrape used to run 14
queries, each waiting up to 2 s for a pooled connection, so with the primary down or the pool exhausted the scrape
outlasted Prometheus' 10 s timeout: the instance went `up` 0 (`OnlineOrderTargetDown`) and lost every series while
that lasted.

`http.server.requests` publishes a percentiles histogram bounded to 5ms-10s plus exact SLO buckets at 50ms, 100ms,
250ms, 500ms, 1s and 2s. The latency objective reads the `le="0.5"` bucket. It and the dashboard's latency panels leave
out `/events/stream`, whose requests stay open until the stream ends (section 13).

**Meters and observations that are off.** Spring Boot binds every Kafka client meter of every consumer and producer:
more than 100 per consumer on a pod that runs 30 consumers, and more per broker node, topic and partition. Only the
consumer lag is read (the "Kafka consumer lag" panel and `OnlineOrderKafkaConsumerLag`), so
`management.metrics.enable` keeps the `kafka.consumer.fetch.manager.records.lag` meters (`_lag`, `_lag_avg` and
`_lag_max`) and turns every other `kafka.*` meter off. Spring Security observes every request's filter chain (before
and after the servlet), the secured request and its authorization: four observations and four spans of a traced
request that nothing reads. A `SecurityObservationSettings` bean (`AppConfig`) turns them off, so Spring Security
does not install them, and keeps the authentication observation of logins. `management.observations.enable` would not
do for them: Spring Security still opens the scope of an authorization observation turned off there, without a span,
and the session read inside it then leaves the request's trace (`OutboxKafkaTraceContinuityTests` failed that way).
Measured on 2026-12-11, the old settings restored by `-D` flags (for the CPU row, Spring Security's observations on a
build without the bean):

| | Old settings | Now |
| --- | --- | --- |
| A pod's series with a broker, two minutes after its start and a few orders | 5,093, 4,028 of them `kafka_` | 1,093, 99 of them `kafka_` |
| That scrape: size, time | 1,125 KB, 14-20 ms | 200 KB, 8-11 ms |
| CPU per request, 8 users reading the cart signed in and a cached menu (h2 profile, a JVM on the host given `-XX:ActiveProcessorCount=2`, six alternating 20 s rounds of about 190,000 requests each) | 179.7 µs, 9,293 requests/s, median 1.10 ms | 154.3 µs, 9,922 requests/s, median 1.02 ms |

A panel or alert on another Kafka client meter adds its key to `management.metrics.enable` and a probe to
`MetricsConfigurationTests`, which pins what passes. Nothing compares the dashboards and alerts with that list, so a
forgotten key leaves the panel empty and the alert silent. A trace query on Spring Security's spans turns them back
on in `AppConfig`.

## 2. Local observability stack

`deploy/observability/docker-compose.yml`: OpenTelemetry Collector `0.165.0`, Tempo `2.10.10`, Prometheus `v3.16.0`,
Grafana `13.3.1`.

| Service | Default host port | Override |
| --- | --- | --- |
| Grafana (anonymous viewer; admin/admin) | 3001 | `GRAFANA_PORT` |
| Prometheus | 9090 | `PROMETHEUS_PORT` |
| Tempo API | 3200 | `TEMPO_PORT` |
| OTLP gRPC / HTTP | 4317 / 4318 | `OTEL_GRPC_PORT` / `OTEL_HTTP_PORT` |
| App (profile `app`) | 8080 / 8081 | `APP_HTTP_PORT` / `APP_MANAGEMENT_PORT` |

The ports listen on 127.0.0.1 only, like those of every compose file in the repository (section 5): Prometheus'
lifecycle API, Grafana's admin login and the app's management port would answer anyone on the network. From another
machine, use an SSH tunnel.

Everything in containers (builds the root `Dockerfile` on first run, seeds the demo data):

```sh
ONLINEORDER_SCRAPE_TARGETS=./prometheus/targets/compose \
  docker compose -f deploy/observability/docker-compose.yml --profile app up -d --build
```

Only the app and what it needs (PostgreSQL, Redis, Kafka, the collector and Tempo), the README's first command:

```sh
docker compose -f deploy/observability/docker-compose.yml --profile app up -d --build onlineorder
```

The app's container has the base pod's memory limit of 1 GiB: its heap is a share of the limit (section 3), and without
one it would be a share of all the memory Docker has.

Stack only, app on the host next to `backend/docker-compose.yml`:

```sh
docker compose -f deploy/observability/docker-compose.yml up -d
cd backend && MANAGEMENT_SERVER_PORT=8081 TRACING_EXPORT_ENABLED=true TRACING_SAMPLING_PROBABILITY=1.0 \
  FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo ./gradlew bootRun
```

Then place an order (UI or API), take the `X-Trace-Id` of the checkout response and open it in Grafana > Explore >
Tempo, or `curl localhost:3200/api/traces/<trace id>`. Grafana > Dashboards > OnlineOrder > "OnlineOrder - Service
overview" shows the metrics; Prometheus > Alerts shows the rules. Tear down with
`docker compose -f deploy/observability/docker-compose.yml --profile app down -v`.

Prometheus scrapes the app's management port through file service discovery: `prometheus/targets/host`
(`host.docker.internal:8081`, the default) or `prometheus/targets/compose` (`onlineorder:8081`), chosen with
`ONLINEORDER_SCRAPE_TARGETS`. Tempo's metrics generator remote-writes span metrics to Prometheus, and latency
histograms carry exemplars that link to traces.

Verified on 2026-10-16 with the app profile (Spring Boot 3.5): a checkout produced one trace in Tempo with the server
span, security spans (none since 2026-12-11, "Metrics and the management port"), `order-events outbox relay`,
`order-events send` and `order-events receive` (`order-events process` since Spring Boot 4, which also adds the Redis
command spans); Prometheus had all four targets up, the onlineorder metrics above, no rule errors and no firing
alerts; every dashboard query evaluated.

### Dashboard

"OnlineOrder - Service overview" (`uid: onlineorder-overview`), filterable by instance:

- Overview: request rate, 5xx ratio, share within 500ms, oldest pending outbox event, FAILED outbox events, dead
  letters in range.
- HTTP per endpoint: requests/s, 5xx ratio, p95 and p99 latency (with trace exemplars), responses by status,
  checkout results.
- HikariCP: active, idle, pending, max; acquire p99 and timeouts.
- Merchant receipts (section 17), with the fraction within two seconds, overdue payments and probe freshness.
- Outbox, Kafka, dead letters: backlog by status, oldest pending age, publish results, consumer lag (max per client
  and per partition), dead letters stored and by replay status.
- JVM and Tomcat: heap, GC pause share, CPU, platform threads and virtual-thread pinning, connections.
- Rate limits and password hashing: `429` refusals per bucket, and in red the requests let through because the
  rate-limit store failed (above zero means requests went through unchecked, all of them when Redis is down;
  `OnlineOrderRateLimiterFailingOpen`); next to them the password-hash threads (section 16), with the hashes and
  checks running and waiting against the threads, and in red those refused with `503`.
- Push signals (SSE): open streams per instance, signals published and delivered per topic, in red the signals lost
  before Redis, next to the streams refused with `429` or `503`, and the subscription stat: the share of the selected
  instances that receive their own push probe (section 13; `OnlineOrderPush*`).

### Alerts

`deploy/observability/prometheus/alerts.yml` (recording rules for the SLO ratios plus alerts); unit tests in
`alerts.test.yml`. Objectives: fewer than 1% of requests answer 5xx; 99% of requests finish within 500ms; 95% of new
paid orders reach the merchant inbox within 2 s (section 17).

| Alert | Fires when | Severity |
| --- | --- | --- |
| `OnlineOrderTargetDown` | `up{job="onlineorder"} == 0` for 1m | critical |
| `OnlineOrderHighErrorRate` | 5xx share > 5% for 5m | critical |
| `OnlineOrderCheckoutErrors` | an instance answered 5xx to > 5% of its checkouts (`POST /payments/checkout`) over 5m, at least 3 of them, for 5m; checkouts are too small a share of all requests for the overall 5% (runbook below) | critical |
| `OnlineOrderLatencySLOFastBurn` | > 14.4% of requests slower than 500ms over 1h and 5m | critical |
| `OnlineOrderLatencySLOSlowBurn` | > 6% slower than 500ms over 6h and 30m, for 15m | warning |
| `OnlineOrderOutboxBacklogStale` / `...Critical` | oldest unpublished event > 2 min / > 15 min, for 5m | warning / critical |
| `OnlineOrderOutboxEventsFailed` | any FAILED outbox event for 1m; retry with `POST /admin/outbox/events/{id}/retry` | warning |
| `OnlineOrderOutboxAggregatesBlocked` | an aggregate has later events held back behind a FAILED one, for 5m; retry it, or abandon it if it can never be published (section 8) | warning |
| `OnlineOrderEventSchemaViolations` | an event broke its schema in the last 15m, per side, including the first one after a start | warning |
| `OnlineOrderDeadLettersGrowing` | a dead letter stored in the last 15m, including the first one after a start (the counter series appears at 1); replay with `POST /dead-letters/{id}/replay` | warning |
| `OnlineOrderHikariPendingSustained` | threads waiting for a connection for 5m | warning |
| `OnlineOrderHikariConnectionTimeouts` | connection requests timed out (503) in the last 5m | warning |
| `OnlineOrderKafkaConsumerLag` | a consumer client > 1000 records behind for 10m | warning |
| `OnlineOrderRateLimiterFailingOpen` | rate-limit store failures in 8 of the last 20 half-minutes (a half-minute counts when a failure falls in the 2 minutes before it): those requests went through unchecked, all of them when Redis is down (runbook below) | warning |
| `OnlineOrderPartitionsAheadLow` / `...Missing` | fewer than 2 monthly partitions past the current month for 1h / none for 10m (section 9) | warning / critical |
| `OnlineOrderPartitionDefaultRows` | rows in a table's default partition for 1h (section 9) | warning |
| `OnlineOrderDbReplicaLagging` | a read replica > 2s behind the primary for 5m (it gets no reads meanwhile; section 11) | warning |
| `OnlineOrderDbReplicaUnavailable` | a read replica gets no reads for 5m (lagging, unreachable or not a standby) | warning |
| `OnlineOrderRefundsGivenUp` | an after-sales refund became `FAILED` in the last 15m, including the first one after a start; retry with `POST /admin/refunds/{id}/retry` (section 12) | warning |
| `OnlineOrderRefundsBackingOff` | refund claims failed (`outcome="backed_off"`) in every 5m window for 15m; a refund is given up only after 10 failed claims in a row (section 12) | warning |
| `OnlineOrderRefundCircuitReopening` | one instance has repeatedly reopened its refund circuit over the last five minutes (section 12) | warning |
| `OnlineOrderRefundGatewaySaturated` | every refund gateway thread was held by a hung call in every 5m window for 10m; no refund is claimed meanwhile (section 12, "A hung gateway") | warning |
| `OnlineOrderAfterSalesDeadlinesFailing` | after-sales deadlines failed and backed off (`outcome="failed"`) in every 5m window for 15m; their cases stay past their deadline (section 12, "Deadlines") | warning |
| `OnlineOrderOrderDeadlinesFailing` | order deadlines (accept and payment timeouts) failed to cancel their orders (`onlineorder_fulfilment_timeouts_total{result="failed"}`) in every 5m window for 15m; those orders stay `PAID` or `PLACED` past their timeout (section 12, "Order deadlines") | warning |
| `OnlineOrderDeadlinesOverdue` | the oldest due refund, after-sales deadline or order deadline has waited over 15 minutes, for 5m: its poller is switched off or stuck, which the alerts on failures do not see, or it cannot get the work done (section 12, "Overdue refunds or deadlines") | warning |
| `OnlineOrderCancellationsUndercaptured` | a paid order was cancelled with a refund above its captured payment in the last 15m; its refund will be given up (section 12) | warning |
| `OnlineOrderPushPublishFailures` | push signals could not be handed on (a failed Redis publish, a full `push-delay`, `push-publisher` or `push-delivery` queue) in every 5m window for 10m; their recipients' consoles fall back to the 60 s poll (section 13) | warning |
| `OnlineOrderPushSubscriptionDown` | an instance has not received its own push probe for 5m (`onlineorder_push_subscribed` at 0): not subscribed to the Redis channel, unable to reach Redis, or with its `push-delivery` thread stuck, so it receives no signal and its consoles poll every 60 s (section 13) | warning |
| `OnlineOrderPushStreamsRefused` | an instance answered `503` to stream connects in every 5m window for 10m: at `PUSH_MAX_STREAMS`, shutting down, its database unreachable, or Redis not saving the session (section 13) | warning |
| `OnlineOrderMerchantReceiptSlow` | fewer than 95% of new paid orders reached the merchant inbox within 2 s over 5m (with at least 20 arrivals), for 2m; check Kafka lag, pending outbox age, password hashing and database waits (section 17) | warning |
| `OnlineOrderMerchantReceiptMissing` | a payment captured 1-15 minutes ago still has no visible merchant row (one with `paid_at`) in the receipt monitor's samples, for 1m: stuck or lost, not merely slow; check the primary with `db/ops/missing_merchant_receipts.sql` and inspect the order consumer before any replay (section 17) | warning |
| `OnlineOrderMerchantReceiptProbeStale` | an instance's receipt monitor has had no successful read of the primary for over 120s, for 1m; check its scheduler and database before trusting the count (section 17) | warning |

On Kubernetes, load the same file into Prometheus (or wrap it in a `PrometheusRule` for the Prometheus Operator) and
make sure the scrape job is named `onlineorder` or adjust `OnlineOrderTargetDown`.

Validate after editing, with the Prometheus tag of `deploy/observability/docker-compose.yml` (CI reads it from there):

```sh
cd deploy/observability/prometheus
docker run --rm --entrypoint /bin/promtool -v "$PWD:/etc/prometheus:ro" -w /etc/prometheus prom/prometheus:v3.16.0 check rules alerts.yml
docker run --rm --entrypoint /bin/promtool -v "$PWD:/etc/prometheus:ro" -w /etc/prometheus prom/prometheus:v3.16.0 test rules alerts.test.yml
docker run --rm --entrypoint /bin/promtool -v "$PWD:/etc/prometheus:ro" -w /etc/prometheus prom/prometheus:v3.16.0 check config prometheus.yml
```

Fulfilment staffing (docs/fulfilment.md "Provisioning merchants and riders"):

- A dead-lettered `order.accepted` with `onlineorder_fulfilment_dispatch_assignments_total{result="no_rider_attempt"}`
  rising means no rider was active and on duty. Get one on duty first: the rider uses `PUT /rider/me/availability`, or
  an admin sets `PATCH /admin/riders/{id}` `{"on_duty": true}` (with `"active": true` for a deactivated rider; new and
  reactivated riders are off duty). Confirm with `GET /admin/riders`, then replay the dead letter; a replay before that
  fails again. Replay it only while the order (the dead letter's `message_key`) is still `ACCEPTED` or `PREPARING`:
  dispatch would still assign a rider to an order an admin completed by hand (docs/fulfilment.md "No rider on duty").
- Deactivating a rider leaves their open deliveries with them (`active_deliveries` in the response). List them with
  `GET /admin/deliveries?rider_id={id}` and move each with `POST /admin/deliveries/{id}/reassign` `{"rider_id": n}` to
  an active, on-duty rider, or reactivate the rider (an order still `ACCEPTED` can also be cancelled). The moves share
  the admin's `admin-deliveries` bucket (60, one more per second): a loop over more than 60 paces at one per second or
  retries a `429 RATE_LIMITED`, which moved nothing. Never clear them with the admin `delivered` endpoint: it completes
  the order.
- `onlineorder_fulfilment_merchant_orders_received_total{staffing="unstaffed"}` counts paid orders of restaurants with
  no active merchant account. They get no accept deadline and wait as `PAID` until a merchant is provisioned
  (`POST /admin/merchants`; the order is already in that restaurant's inbox) or an admin moves them.
- The accept timeout is on by default (`FULFILMENT_ACCEPT_TIMEOUT_ENABLED=true`) and only covers staffed restaurants.
- Who changed a staff account or a delivery is in `GET /admin/audit-log`: `merchant.create`, `merchant.update`,
  `rider.create`, `rider.update` and `delivery.reassign` with the admin, `rider.availability` and the rider's own
  `delivery.picked_up` / `delivery.delivered` with the rider's login (`ROLE_RIDER`).

Rate limiter failing open (`OnlineOrderRateLimiterFailingOpen`, docs/correctness.md "Security and Abuse Controls"):

- What it means: the token-bucket check of rate-limited requests (every write endpoint) failed in Redis, for some or all
  requests, in 8 of the last 20 half-minutes (a half-minute counts when a failure falls in the 2 minutes before it):
  Redis down or unreachable, slower than `REDIS_TIMEOUT` (500ms), out of memory, or refusing the bucket script. A dense
  outage fires it about 4 minutes in; sparse traffic whose rate-limited requests keep failing (one every 3 minutes)
  within about 8 minutes, since a gap between failures does not restart the count; a blip of up to about a minute and a
  half does not fire it. `RateLimitingFilter` fails open per request, so those requests reached their handlers without
  taking a token; when every check fails, login and signup have no per-IP limit meanwhile (the per-account lockout after
  failed logins still applies), nor do checkout, payment and the staff commands. The first failure of a route only
  registers its series, so one failure never fires.
- Where: `sum by (instance, route) (increase(onlineorder_security_rate_limit_store_failure_total[2m]))`, or the
  dashboard's "Rate limits and password hashing" row. Every instance failing points at Redis, one instance at its
  network path. The WARN log "Rate-limit store unavailable for route ... Failing open." carries the exception
  (connection refused, command timeout, `OOM command not allowed`, `NOPERM`); a script that returned no result counts
  without a log line.
- Check Redis: `redis-cli PING`; `INFO memory` (`used_memory` against `maxmemory`; with `maxmemory-policy noeviction`
  a full Redis refuses the script's `HSET`); `redis-cli --latency` and `LATENCY LATEST`; `INFO clients` against
  `maxclients`; and that the application's Redis user may run `EVALSHA` and `EVAL` (`ACL GETUSER <user>`). Redis also
  holds the sessions and the catalog's L2 cache, so a full outage shows in `/actuator/health` (`DOWN`) and the 5xx
  rate too (the readiness probe leaves Redis out, section 4); a failure that only the script hits shows only here.
- It resolves about 8.5 minutes after the last failure. Nothing needs replaying: the requests let through ran normally.
  Buckets refuse again from the first successful check (a bucket whose key is gone starts full). Do not silence the
  alert with `SECURITY_RATE_LIMIT_ENABLED=false`: that removes the limits for good and hides the next failure.

Checkout failing (`OnlineOrderCheckoutErrors`):

- What it means: one instance answered 5xx to more than 5% of its `POST /payments/checkout` requests over 5 minutes, at
  least 3 of them, for 5 minutes. Browsing and polling make most of the requests, so `OnlineOrderHighErrorRate` can stay
  quiet meanwhile, the more so when one instance fails alone.
- Where: the dashboard's "5xx error ratio by endpoint" and "Checkout results" panels for that instance;
  `onlineorder_checkout_requests_total{result="failure"}` counts the failures that reached the checkout by `reason`
  (the exception's class), each with a WARN "Checkout failed: ... reason=...".
- The 503s, which the client retries with the same `Idempotency-Key`: the WARN "Database busy, answered 503: POST
  /payments/checkout: ..." is a statement past `lock_timeout` (3 s), usually behind a hot item's stock row (section 14),
  or past `statement_timeout`; a saturated pool fires `OnlineOrderHikariConnectionTimeouts` too; `STOCK_BUSY` comes from
  the opt-in hot-item gate (`STOCK_HOT_ITEM_IDS`, section 18) and "Checkout is busy" from the opt-in admission gate
  (`ADMISSION_ENABLED`, `onlineorder_admission_checkout_rejected_total`, section 17). A pod that cannot issue order
  numbers (section 9) fails its checkouts and nothing else: after a clock step back of more than
  `APP_IDS_MAX_CLOCK_BACKWARD` (50ms), until its clock has caught up
  (`onlineorder_ids_clock_backward_total{outcome="refused"}`; check the node's NTP), and without a worker-id lease
  (`onlineorder_ids_worker_id` at -1, its database unreachable for longer than the lease TTL), until it holds one again.
  The WARN "Session store unavailable, answered 503: POST /payments/checkout: ..." is a checkout that ran, but whose
  session Redis could not save afterwards (section 1); one whose session Redis could not even read reaches no route and
  counts for `OnlineOrderHighErrorRate` only.
- A 500 is a bug: the ERROR line "Unhandled exception in POST /payments/checkout" carries the trace id (section 1).

## 3. Container image

The release publishes the image of `backend/Dockerfile`, built from the jar CI built (section 6); the
root `Dockerfile` builds the same runtime from source, and of the workflows only `docker-quick-start.yml` builds it
(section 5). The root `Dockerfile` builds the frontend in `node:24.22.3-bookworm-slim` (`npm ci`,
`npm run build`), the jar in `gradle:9.9.3-jdk21-noble` (the npm-based `buildFrontend` task is skipped there and the
stage's build output is embedded instead), extracts Spring Boot layers with `-Djarmode=tools`, and runs on
`eclipse-temurin:21.0.13.1_2-jre-noble` as uid 10001 with `JAVA_OPTS="-XX:+UseG1GC -XX:MaxRAMPercentage=55.0
-XX:InitialRAMPercentage=50.0 -XX:+ExitOnOutOfMemoryError -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/dumps
-XX:HeapDumpGzipLevel=1 -Xlog:gc*:file=/tmp/gc.log:..."` (override `JAVA_OPTS` to change them). Ports: 8080
application, 8081 management when the deployment sets `MANAGEMENT_SERVER_PORT=8081`.

`backend/Dockerfile` packages a jar built beforehand (`cd backend && ./gradlew bootJar`, then `docker build backend`) on
the same pinned Java 21 runtime, layered and non-root. The release builds its image this way, from the jar CI built
(section 6). Use `docker build --platform linux/amd64 backend` to build for another architecture.

**Operating-system packages.** The runtime stage of both Dockerfiles begins with
`apt-get update --error-on=any && apt-get upgrade`, so an image holds the package fixes Ubuntu had published when it was
built. The base tag by itself lags behind them: Docker rebuilds `eclipse-temurin:21.0.13.1_2-jre-noble` when it updates
`ubuntu:noble`, about twice a month, and the Temurin Dockerfile installs its packages without upgrading the others. The
release's scan (section 6) fails on a HIGH or CRITICAL finding that has a fix, so each such fix stopped releases until
the next rebuild: the glibc fix of 2026-12-08 (CVE-2026-136270) reached the tag on 2026-12-16, and a fix for `login` and
`passwd` (shadow, CVE-2026-150246) followed 18 hours after that rebuild, with the next one due in January. Scanned on
2026-12-18 with Trivy 0.75.0 and the release's flags (operating-system packages only), the tag as rebuilt has those
2 HIGH findings and a copy of it from 2026-11-30 has 5 (glibc in `libc6`, `libc-bin` and `locales` too); the images
built on either have none, and none of a lower severity that has a fix either (the tag as rebuilt has 6). The step
upgraded 7 packages on the first and 41 on the second, in about 10 s and 15 s.

The step has a price. An image build needs Ubuntu's archive (`archive.ubuntu.com` and `security.ubuntu.com` for
linux/amd64, `ports.ubuntu.com` for linux/arm64: about 35 MB of package lists, then the packages) and fails without it;
in the release that is before the scan and the push, so nothing is published: run the failed job again. That is what
`--error-on=any` is for: left alone, `apt-get update` only warns when it cannot reach the archive and exits 0,
`apt-get upgrade` then finds nothing to do, and the build passes with no package upgraded. The upgraded files are in the
image twice, in the base's layers and in the step's: for the 7 packages above, 4.5 MB more to pull (15.5 MB on disk),
for the 41 it is 27 MB (95 MB). Two builds of one commit can hold different package versions when Ubuntu published a fix
between them, as they already could when the base tag was rebuilt in between; the SBOM of a release lists what its image
holds. A local `docker build` keeps the upgraded layer in its build cache while the base image stays the same, so it
repeats the packages of its first build: `docker build --pull --no-cache` fetches the newest base and the day's fixes
(the release's builder starts empty on every run). And the step brings no fix that Ubuntu has not published, none that
the archive server it reached does not list yet (Ubuntu's indexes carry no expiry date, so apt accepts an older one
without a word; on 2026-12-18 one of the 12 addresses of `archive.ubuntu.com` served a `noble-updates` index almost
three hours older than the others), none that needs a package installed or removed (`apt-get upgrade` does neither; in
both cases a HIGH or CRITICAL fix left out still fails the release's scan), and none for the JRE, which the base image
unpacks from Adoptium's own archive: a new Java release still means a new tag in both files.

**Collector and memory.** Left alone, the JVM picks its collector by the size of the container: with less than 1792 MB
of memory, or a single CPU, it takes Serial, otherwise G1. The base and staging pods (1Gi) would have run Serial and the
production pods (2Gi) G1, so the image names G1. The heap is at most 55% of the limit (564 MiB at 1Gi, about 1.1 GiB at
2Gi) and starts at 50%. The rest is not spare: the JVM takes about 370 MiB besides the heap, and the kernel kills a
container at its limit, so at the 75% of earlier images a 1Gi pod with a leaking heap was OOM-killed while the heap had
room left (685 of its 768 MiB committed 4 s before the kill), and no `OutOfMemoryError` wrote a heap dump ("A full heap"
below). GC events go to `/tmp/gc.log` (rotated, 5 files of 8 MB), not to stdout, which stays the application's JSON log:
`kubectl exec <pod> -- tail -f /tmp/gc.log`. An `OutOfMemoryError` writes a heap dump to `/dumps` before it ends the
process (`ExitOnOutOfMemoryError`); the runbook below says what to do with it.

Measured on 2026-11-26 in a container with the base pod's limits (1Gi, 2 CPUs, read-only root, a 256 MB `/tmp`) and the
image's heap of the time (75%, 768 MiB) against fresh PostgreSQL, Redis and Kafka containers, with
`load-tests/order-flow.js` for 90 s, rate limiting off and native memory tracking on, on
`eclipse-temurin:17.0.20.1_1-jre-noble`, the Java 17 image of the time (not repeated on Java 21):

| Collector | Load | req/s | p95 / p99 | Failed | Pauses under load: count, average, longest | Longest pause during startup | Container memory, peak |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Serial (the JVM's choice) | 30 VUs | 78 | 60 / 133 ms | 0 | 38, 7.0 ms, 14.7 ms | 84 ms (4 full collections) | 582 MiB |
| G1 | 30 VUs | 79 | 59 / 138 ms | 0 | 34, 5.1 ms, 9.3 ms | 8.4 ms (no full collection) | 644 MiB |
| Serial (the JVM's choice) | 100 VUs | 119 | 1319 / 3054 ms | 0.57% | 60, 8.7 ms, 16.5 ms | 79 ms (4 full collections) | 704 MiB |
| G1 | 100 VUs | 118 | 1234 / 3075 ms | 0.18% | 51, 8.3 ms, 88 ms | 22 ms (no full collection) | 696 MiB |

What it shows:

- 1Gi is enough for G1 at these loads. Its own structures take about 50 MiB (native memory tracking: `GC` 52 MiB),
  next to Metaspace 104 MiB and the code cache 66 MiB, and the container stayed 320 MiB or more under its limit; it was
  never OOM-killed. Its heap never filled, though: a full heap needs the 55% ("A full heap" below).
- The collector does not decide the latency here. At a load two CPUs can serve (30 VUs, about half of them busy),
  both pause for a few milliseconds and p95 and p99 are the same. What G1 removes are Serial's full collections for
  Metaspace during startup (up to 84 ms) and the difference between the environments.
- A pod with two CPUs serves about 120 req/s of this flow. At 100 VUs both CPUs are saturated: p95 passes one
  second, and Redis commands begin to exceed their 500 ms timeout, which fails 0.2-0.6% of the requests. Scale out
  on CPU before that (the HPA does), not on memory.

Profile `pod` of `load-tests/bench/compose.yml` (`MODE=pod` of `load-tests/bench/run.sh`; section 16, "Request
threads: virtual threads") runs an image of the application in a container of that shape, without native memory
tracking.

**A full heap.** Measured on 2026-12-11 on Java 21 in a container of the base pod's shape (1Gi without swap, 2 CPUs,
read-only root, `/tmp` and `/dumps` on disk like the pod's `emptyDir`s) against fresh PostgreSQL, Redis and Kafka
containers, under `load-tests/order-flow.js`, with a Java agent added for the test that, from 150 s after the start,
keeps 4 MiB more of the heap every second, as a leak would:

| `MaxRAMPercentage` | Load | Heap limit | How it ended | Heap then | Container memory besides the heap | Container memory, peak | Heap dump |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 75 (earlier images) | 30 VUs | 768 MiB | killed by the kernel, `OOMKilled` (exit 137), with 280-320 MiB leaked | not full: 629 MiB committed at the last sample, 685 MiB in the last GC log line, 4 s before the kill | 358 MiB | 988 MiB | none, and no log line |
| 55 | 30 VUs | 564 MiB | `OutOfMemoryError`, heap dump, exit 3 | 564 MiB, full | 368 MiB | 935 MiB | 39 MB in 3.3 s |
| 55 | 100 VUs | 564 MiB | `OutOfMemoryError`, heap dump, exit 3 | 564 MiB, full | 355 MiB | 923 MiB | 41 MB in 3.8 s |

Container memory is the container's anonymous memory (`anon` in the cgroup's `memory.stat`; the page cache comes on
top, and the kernel reclaims that first), and besides the heap is that minus the committed heap. Of the 355-368 MiB,
the `jvm_memory_committed_bytes{area="nonheap"}` series (Metaspace, the code cache) show 204-216 MiB; the rest is
G1's own structures, 188 thread stacks, the JIT compilers and malloc, which no meter shows. So the heap has to leave
the JVM about 370 MiB and some room: 55% leaves 460 MiB at 1Gi, and with the heap full the container's anonymous memory
stayed 89-101 MiB under its limit; 75% leaves 256 MiB. A 2Gi pod has about 1.1 GiB of heap at 55% and about 550 MiB to
spare. A change that adds platform threads, classes or native buffers takes from that room.

**Runbook: out of memory, high CPU, a deadlock.**

- Out of memory: the JVM writes its heap, gzip-compressed, to `/dumps/java_pid1.hprof.gz` (it is PID 1 in the
  container), then exits with code 3, and the kubelet restarts the container in the same pod. `/dumps` is the pod's
  1Gi `emptyDir`, so the dump outlives that restart, though not the pod: a deleted, evicted or rescheduled pod takes it
  along. `kubectl logs <pod> --previous` shows "Dumping heap to /dumps/java_pid1.hprof.gz ..." and "Heap dump file
  created". Copy the dump and remove it, since the JVM writes no other while it exists ("Unable to create
  /dumps/java_pid1.hprof.gz: File exists"), then unpack it and open the `.hprof` in Eclipse MAT (Leak Suspects, the
  dominator tree). The GC log of the run that ran out is the newest rotated `/tmp/gc.log.<n>`. A container that
  `kubectl describe pod` shows as `OOMKilled` (exit 137) reached its memory limit before its heap filled, so it wrote
  no dump and logged nothing about it: the JVM's memory besides the heap outgrew the room the 55% leaves ("A full
  heap" in section 3), or `JAVA_OPTS` set a larger heap.

  A dump holds whatever the JVM had in memory: the values of `onlineorder-secrets` (the database, Redis and Kafka
  credentials), session ids, and the passwords of logins and the card numbers and CVVs of payment checkouts in
  flight. Treat it like that Secret. Only operators who may read the Secret should have `pods/exec` (which
  `kubectl cp` uses too) and `pods/ephemeralcontainers` (`kubectl debug`, below) in the namespace. Copy and analyse a
  dump only on a restricted machine, delete every copy (the `.hprof.gz` and the unpacked `.hprof`) once the analysis
  is done, and rotate the credentials if a copy left that machine. The same goes for a dump `jcmd` writes (below).

  ```sh
  kubectl -n <ns> cp <pod>:/dumps/java_pid1.hprof.gz java_pid1.hprof.gz
  kubectl -n <ns> exec <pod> -- rm /dumps/java_pid1.hprof.gz
  gunzip java_pid1.hprof.gz
  ```

  Compressed, a dump is a fraction of the heap (5 MB for a full 16 MB heap of small objects, 22 MB uncompressed), so
  the volume holds one of a production pod's 1.1 GiB heap as well, unless that heap is mostly incompressible bytes: a
  volume over its limit gets the pod evicted, dump included.
- High CPU or a deadlock: take thread dumps. The image is a JRE without `jcmd` or `jstack`, but `kill -3` makes the
  JVM print one to its standard output, between the JSON log lines, with each thread's CPU time (`cpu=`) and, at the
  end, any Java-level deadlock it found ("Found one Java-level deadlock"). For CPU take two or three, ten seconds
  apart: the busy threads are those whose `cpu=` grows. `top -H` shows them too; its thread id is the number in
  brackets after the thread's `#<id>` in the dump (`#21 [25347]`), which `nid=` repeats except on a carrier that is
  running a virtual thread. Such a dump lists platform threads only. Requests run on virtual threads (section 16,
  "Request threads: virtual threads"), so a busy request shows as a busy carrier, `ForkJoinPool-1-worker-N` with
  "Carrying virtual thread #<id>", without the request's frames; the JSON dump of `jcmd` below has every thread's
  stack, the virtual ones included (look the id up as `tid`). Password hashing is the exception: a login's check and
  a signup's hash show as a busy platform thread `password-hash-N`, with their frames, while the request's virtual
  thread waits parked.

  ```sh
  kubectl -n <ns> exec <pod> -- kill -3 1
  kubectl -n <ns> logs <pod> --since=1m
  kubectl -n <ns> exec <pod> -- top -H -b -n 1 -p 1
  ```

  `jcmd` (`Thread.print`, `Thread.dump_to_file`, `GC.class_histogram`, `GC.heap_dump -gz=1 /dumps/live.hprof.gz`) runs
  from a JDK image in an ephemeral container that targets the application container's processes. It runs as the pod's
  uid 10001, as attaching to the JVM requires, and `--profile=restricted` meets the namespaces' Pod Security level.
  JDK 17's `jcmd` looks for the attach socket of a JVM that shares its PID namespace in its own `/tmp`, not in the
  JVM's (tested on 17; JDK 21's `jcmd` was not tried), so the command first starts the JVM's attach listener through
  the JVM's `/tmp` (`/proc/1/root/tmp`) and links the socket. The JVM writes the JSON dump to its own `/dumps`:

  ```sh
  kubectl -n <ns> debug -it <pod> --profile=restricted --target=onlineorder \
    --image=eclipse-temurin:21.0.13.1_2-jdk-noble -- sh -c 'touch /proc/1/root/tmp/.attach_pid1 && kill -3 1 &&
      sleep 2 && ln -s /proc/1/root/tmp/.java_pid1 /tmp/.java_pid1 && jcmd 1 Thread.print &&
      jcmd 1 Thread.dump_to_file -format=json -overwrite /dumps/threads.json'
  kubectl -n <ns> cp <pod>:/dumps/threads.json threads.json
  ```

**Time zone.** The server runs in UTC: `OnlineOrderApplication.main` makes UTC the JVM's default zone before Spring
starts, so neither the host's or container's `TZ` nor `-Duser.timezone` in `JAVA_OPTS` changes it (the image sets
neither). Every timestamp is UTC wall-clock time without an offset (`LocalDateTime` in `TIMESTAMP` columns and in the
JSON), the PostgreSQL sessions of the pool and of Flyway are UTC, and so are the log timestamps; the frontend reads the
JSON's timestamps as UTC (docs/correctness.md "Timestamps and time zone"). Operator SQL that compares with the current time uses
`now() AT TIME ZONE 'UTC'` (the runbook queries) or runs with `PGTZ=UTC` (`db/ops/repair_order_history.sql`).
Rows written by a server in another zone keep that zone's wall-clock time; nothing converts them. The images already
ran in UTC, so their deployments see no change. A backend whose JVM was not in UTC (`bootRun` on a laptop in another
zone) left older rows that now read as shifted by its offset, deadlines and request windows included. Reset a local
or demo database as AGENTS.md describes (recreate `onlineorder`, or delete the volume `backend_onlineorder-pg16-local`),
and sign out and in again afterwards: a session from before the reset keeps the customer id it remembers for up to 5
minutes after its last database read, also through a login sent with its cookie (section 6, "Sessions across a rollout
or rollback").

```sh
docker build -t onlineorder:local .
```

## 4. Kubernetes

`deploy/k8s/base` holds the Deployment, Service (port 80 -> 8080 only), HPA, PodDisruptionBudget, Ingress
(`ingressClassName: nginx`, TLS), NetworkPolicy, ServiceAccount and a generated ConfigMap. Overlays:

| | staging | prod |
| --- | --- | --- |
| Namespace (Pod Security `restricted`) | `onlineorder-staging` | `onlineorder-prod` |
| HPA min/max | 1 / 2 | 3 / 6 |
| Resources (request / limit) | 500m, 768Mi / 2 CPU, 1Gi | 1 CPU, 1536Mi / 2 CPU, 2Gi |
| Trace sampling | 1.0 | 0.1 |
| Host | `staging.onlineorder.example.com` | `onlineorder.example.com` |

Pod details: non-root uid 10001, read-only root filesystem with `emptyDir` volumes on `/tmp` (256Mi) and `/dumps`
(1Gi, heap dumps, section 3), all capabilities dropped, RuntimeDefault seccomp, no service account token. Startup
probe `/actuator/health/liveness` on 8081 (up to 3 minutes for Flyway), liveness the same, readiness
`/actuator/health/readiness` with the readiness state only
(`MANAGEMENT_HEALTH_READINESS_INCLUDE`): a database or Redis outage reaches every pod at once, and failing readiness on
all of them would leave the Service without endpoints, so that the Ingress would answer `503` even for the static
assets and the cached catalog (which falls back to L1 and the database when Redis fails). `/actuator/health` still
reports both. Shutdown: `preStop` sleeps 10s so the endpoint removal reaches kube-proxy and the Ingress, then SIGTERM
starts Spring's graceful shutdown (`SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE=30s`);
`terminationGracePeriodSeconds: 60` covers both. Prometheus scrapes pods through `prometheus.io/scrape|port|path`
annotations (8081, `/actuator/prometheus`); the NetworkPolicy opens 8081 only to the `monitoring` namespace.

PostgreSQL, Redis and Kafka are managed services. Replace the `example.internal` addresses in the overlays, then
create the Secret (never commit it; use your secret manager or External Secrets in real clusters):

```sh
kubectl -n onlineorder-staging create secret generic onlineorder-secrets \
  --from-literal=DATABASE_USERNAME=onlineorder \
  --from-literal=DATABASE_PASSWORD='<password>'
# optional, when the managed services require them:
#   SPRING_DATA_REDIS_PASSWORD, SPRING_DATA_REDIS_SSL_ENABLED=true
#   SPRING_KAFKA_SECURITY_PROTOCOL=SASL_SSL, SPRING_KAFKA_PROPERTIES_SASL_MECHANISM, SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG
kubectl apply -k deploy/k8s/overlays/staging
kubectl -n onlineorder-staging rollout status deployment/onlineorder
```

**Transport security.** The overlays' `sslmode=require` encrypts the database connections but does not verify the
server's certificate, so whoever can redirect the traffic (DNS, a route) can still read it. Redis and Kafka connections
are plaintext unless their TLS is turned on. For production:

- PostgreSQL: `sslmode=verify-full&sslrootcert=<file>` in `DATABASE_URL` and in every `DATABASE_REPLICA_URLS` entry,
  with the provider's CA bundle mounted read-only from a Secret or ConfigMap (the root filesystem is read-only, and the
  driver's default `~/.postgresql/root.crt` is not there), and host names in the URLs that the certificate names.
- Redis: `SPRING_DATA_REDIS_SSL_ENABLED=true` (the host name is verified); a private CA goes in an SSL bundle,
  `SPRING_SSL_BUNDLE_PEM_REDIS_TRUSTSTORE_CERTIFICATE=file:<file>` with `SPRING_DATA_REDIS_SSL_BUNDLE=redis`.
- Kafka: `SPRING_KAFKA_SECURITY_PROTOCOL=SSL`, or `SASL_SSL` with the brokers' SASL settings (the client verifies the
  brokers' host names by default); a private CA through `SPRING_KAFKA_SSL_TRUST_STORE_LOCATION=file:<file>` with
  `SPRING_KAFKA_SSL_TRUST_STORE_TYPE=PEM`.

**Ingress controller.** Both Ingresses are written for ingress-nginx (its class and its annotations), which was
[retired in March 2026](https://kubernetes.io/blog/2025/11/11/ingress-nginx-retirement/): no releases, bug fixes or
security fixes any more, while the Ingress API itself stays. Choose a maintained controller or the Gateway API before
the first real deployment. A replacement has to provide what the annotations and that controller's defaults give now:
request bodies of at most 1 MiB, buffered before a pod gets them (section 16), the redirect to HTTPS, response buffering
for `/` but neither buffering nor compression for `/events/stream` (section 13), whose read timeout stays well above the
25 s between keepalives (120 s now), both Ingresses of the host merged into one server, an `X-Forwarded-For` that the
proxy sets itself, from an address Tomcat believes (docs/correctness.md "Security and Abuse Controls"), and an idle
timeout on its connections to the pods below Tomcat's 75 s (`SERVER_TOMCAT_KEEP_ALIVE_TIMEOUT` below).

**Connection budget.** A pod keeps its whole pool open (`minimum-idle` is unset, so Hikari's pool has a fixed size), and
with read replicas the replica lag monitor holds one connection more to the primary and to each replica. A rolling
update (`maxSurge: 1`, `maxUnavailable: 0`) runs one pod more than the replica count, and Kubernetes starts the next new
pod as soon as an old one begins terminating, while that one keeps its pool through the 10 s `preStop` and the shutdown,
so for a few seconds of each step `maxReplicas + 2` pods hold full pools. That count assumes an old pod closes its pool
within a few seconds after its `preStop`, before the pod after the next one opens its own (each step should take about
10 s: the application starts in about 4.5 s and the startup probe checks every 5 s). A quiet shutdown took 0.5 s in a
run without push streams, and open streams do not lengthen it, since a pod completes them before Tomcat's graceful
shutdown; one that waits on a long request, or on a Kafka producer that cannot reach its broker, keeps one more pool
open for those seconds. Keep `(maxReplicas + 2) x (DATABASE_POOL_MAX_SIZE + 1 with replicas)` within `max_connections`
less `superuser_reserved_connections` (3), PostgreSQL 16's `reserved_connections` (0) and room for operators. Flyway's
own two connections close before a starting pod opens its pool, so they add nothing. A pod that vanished without
closing its pool (a lost node) adds its pool to the count until the server gives up on its connections, about 2
minutes (the TCP keepalives and `tcp_user_timeout`), or `DATABASE_IDLE_IN_TRANSACTION_TIMEOUT_MS` (60 s) after the last
statement for one inside a transaction ("Environment" below); its replacement opens a full pool meanwhile.

| | Pool per pod | Pods (HPA) | Primary: at maxReplicas / rollout peak | Each replica at the peak | The database's `max_connections` |
| --- | --- | --- | --- | --- | --- |
| base | 18 | 2-3 | 54 / 90 | no replicas | PostgreSQL's default of 100 (97 for a login that is not a superuser) |
| staging | 18 + 1 | 1-2 | 38 / 76 | 84 (20 + 1 per pod) | the default |
| prod | 20 + 1 | 3-6 | 126 / 168 | 128 (15 + 1 per pod) | at least 171 plus room for operators; a hot standby's is at least the primary's |

Earlier the budget counted `maxReplicas x DATABASE_POOL_MAX_SIZE` alone, and base and staging had a pool of 30: 150 and
124 connections at a rollout's peak, against the default's 97. The smaller pool costs little where a pod's CPU is the
limit. Measured on 2026-12-11 on the pod of `load-tests/bench/compose.yml` (2 CPUs, 1Gi) at 400 VUs with `LOGIN=once`,
its CPU throttled in every second, over the last 120 s of two runs of each pool in both orders: a pool of 18 served
907-915 req/s against 918-928 with 30, and the requests took as long in the application (p50 3.5 against 3.4 ms, p95
25.6 against 25.3 ms, p99 87 against 89 ms in the pair that recorded it). No request timed out waiting for a connection;
a borrow (the Kafka consumers' and pollers' included) waited 0.8-1.0 ms on average with 18 and 0.2-0.3 ms with 30. The
first 30 s, when the 400 VUs signed in at once and 2,130-2,180 attempts got the password hashing `503` (66 fit at a time
on 2 CPUs) until every VU was in, fall before that window.

Section 16 compares the pool with the pod's Kafka consumer threads. Flyway migrates on startup; concurrent pods wait on
Flyway's lock. Demo seed data (`db/demo`) is not enabled in either overlay.

Validate the manifests:

```sh
kubectl kustomize deploy/k8s/overlays/staging > /tmp/staging.yaml
docker run --rm -v /tmp:/m:ro ghcr.io/yannh/kubeconform:v0.7.0 -strict -summary -kubernetes-version 1.31.0 /m/staging.yaml
```

### Environment

| Variable | Default | Where it is set |
| --- | --- | --- |
| `DATABASE_URL`, `DATABASE_USERNAME`, `DATABASE_PASSWORD` | local PostgreSQL on 5433 | ConfigMap / Secret; the overlays' `sslmode=require` does not verify the server ("Transport security" above) |
| `DATABASE_POOL_MAX_SIZE` | 30 | ConfigMap: 18, prod 20 ("Connection budget" above) |
| `DATABASE_SOCKET_TIMEOUT_SECONDS` | 15: the longest a statement on the primary's pool waits for an answer before the driver drops its connection, so a primary that stops answering without closing connections (a failover that moved its address, a lost network path) frees the requests and connections then, not when TCP gives up (about 15 minutes on Linux, never for a statement the primary already acknowledged). Keep it above `DATABASE_STATEMENT_TIMEOUT_MS` (10 s); the replica pools use `DATABASE_REPLICA_SOCKET_TIMEOUT` (section 11), and Flyway's migration connections have none | - |
| `DATABASE_IDLE_IN_TRANSACTION_TIMEOUT_MS` | 60000: PostgreSQL ends the session of a pooled connection whose transaction has sent nothing for this long (`idle_in_transaction_session_timeout`, set with the statement and lock timeouts on every pooled connection, the replica pools' too), so a client that vanished mid-transaction (a lost node, a cut network path) holds its locks for a minute after its last statement, not until TCP gives up. Keep it well above any transaction's normal idle gap: none of the application's waits that long between statements, since the refund gateway, Kafka sends and password hashes run outside transactions (an admin's new staff login hashes inside one, for seconds at most); a transaction ended this way fails on its next statement with `25P03`, or with a connection error (`08006`) when the driver sees the closed socket first, and the pool replaces the connection. The same connections set the server's TCP keepalives (fixed: a probe after 60 s without traffic, then every 10 s, 6 unanswered end the session) and `tcp_user_timeout` (120 s: data the server sent that stays unacknowledged that long ends the session, a case keepalives do not probe), so the connections of a pod that vanished without closing them free their slots, and their locks, after about 2 minutes, also when the server was still sending one a result, not after the operating system's defaults of about 2 hours idle or 15 minutes mid-send ("Connection budget" above). The replica lag monitor's connection keeps the server's defaults | - |
| `DATABASE_REPLICA_URLS`, `DATABASE_REPLICA_POOL_MAX_SIZE` | empty (no replicas), 20 | overlays (staging 1 replica, prod 2 with 15 each); section 11 |
| `DATABASE_REPLICA_USERNAME`, `DATABASE_REPLICA_PASSWORD` | the primary's login | Secret, only for a separate replica login |
| `REDIS_HOST`, `REDIS_PORT`, `SPRING_DATA_REDIS_PASSWORD` | localhost:6379 | ConfigMap / Secret |
| `REDIS_SESSION_NAMESPACE` | `onlineorder:session` (the session format version `:v2` is always appended) | - |
| `KAFKA_BOOTSTRAP_SERVERS`, `KAFKA_ORDER_TOPIC_REPLICAS` | localhost:9092, 1 | ConfigMap (3 replicas, so `min.insync.replicas=2`; section 8) |
| `KAFKA_CONSUMER_SESSION_TIMEOUT_MS` | 15000: how long the broker waits for a consumer's heartbeats (every 3 s) before it hands that consumer's partitions to the other instances. A pod that stops cleanly leaves its groups at once; one killed without a shutdown (`SIGKILL`, an OOM kill, a lost node) holds its share of all ten consumer groups until its sessions expire: 47 s at the Kafka client's default of 45 s, 15 s now ([measurements](resilience.md#takeover-with-a-15-s-consumer-session-timeout-2026-12-19)). The price: a pod that sends no heartbeat for 15 s while it still runs (a long GC pause, a CPU starved by its limit) is taken out of its groups too, each of them rebalances with every member pausing (the client's default assignor, `range`, is eager), and the records it had not committed are delivered again, which `processed_events` absorbs. Kafka chose 45 s on purpose (KIP-735), so that a session outlasts one request that times out (30 s). A killed pod's claimed outbox batch still waits for `OUTBOX_CLAIM_TIMEOUT` (30s) and its claimed refund for `AFTER_SALES_REFUND_CLAIM_TIMEOUT` (60s). Remove the setting if the consumers move to `group.protocol=consumer`: the broker sets the timeout there, and the client refuses to start with it | - |
| `MANAGEMENT_SERVER_PORT` | unset (actuator on 8080) | ConfigMap and observability compose: 8081 |
| `TRACING_EXPORT_ENABLED` | false | ConfigMap: true |
| `OTEL_EXPORTER_OTLP_TRACES_ENDPOINT` | `http://localhost:4318/v1/traces` | ConfigMap: in-cluster collector |
| `TRACING_SAMPLING_PROBABILITY` | 0.1 | overlays |
| `KAFKA_OBSERVATION_ENABLED` | true | - |
| `SESSION_COOKIE_SECURE` | false | ConfigMap: true |
| `SESSION_COOKIE_NAME` | `SESSION` | ConfigMap: `__Host-SESSION` (below the table) |
| `SERVER_REQUEST_HEADER_FORWARDED_STRATEGY` | unset (Boot picks web-server on Kubernetes) | ConfigMap: web-server, stated explicitly (client IP for rate limits from `X-Forwarded-For`, believed only from a proxy with a private address: docs/correctness.md "Security and Abuse Controls"). Spring Boot 4.2 deprecated `server.forward-headers-strategy=native` for it |
| `SPRING_LIFECYCLE_TIMEOUT_PER_SHUTDOWN_PHASE` | 30s | ConfigMap |
| `SERVER_TOMCAT_KEEP_ALIVE_TIMEOUT` | 75s: how long Tomcat keeps a connection open idle between requests. Keep it above the idle timeout of every proxy that reuses connections to the pods: ingress-nginx's `upstream-keepalive-timeout` (60 s by default, a setting of the controller's ConfigMap with no Ingress annotation). Below it, Tomcat closes connections the proxy still reuses, and a `POST` sent into one is answered `502` by nginx without reaching the application, so no metric of the application sees it. Earlier images did not set the property, so it was the 10 s `SERVER_TOMCAT_CONNECTION_TIMEOUT`, which still bounds a new connection's wait for its first request and every read and write within a request, but no longer the idle wait between requests | - |
| `WEB_VIRTUAL_THREADS_ENABLED` | true: requests on 8080 run on virtual threads; `false` puts them on Tomcat's pool (`SERVER_TOMCAT_THREADS_MAX`, 200) (section 16, "Request threads: virtual threads") | - |
| `SECURITY_RATE_LIMIT_ENABLED` | true (the `h2` profile turns it off) | - (`false` only for load tests: `load-tests/order-flow.js` signs up and logs in from one IP and pays faster than `payment-checkout` refills) |
| `SECURITY_RATE_LIMIT_BUCKET_TTL` | 2m (legacy name `SECURITY_RATE_LIMIT_WINDOW`): expiry of a bucket's Redis key after its last request, never shorter than the bucket's full refill plus one interval | - |
| `JAVA_OPTS` | see the image | image |
| `APP_IDS_WORKER_ID_SOURCE` | `static` (with `APP_IDS_WORKER_ID`, default 0) | ConfigMap: `lease` (section 9) |
| `CLEANUP_AUDIT_LOG_RETENTION`, `CLEANUP_ORDER_STATUS_HISTORY_RETENTION` | `0d` (kept forever) | - |
| `PARTITIONS_MONTHS_AHEAD`, `PARTITIONS_LOCK_TIMEOUT`, `PARTITIONS_MAINTENANCE_ENABLED` | 3, 1s (keep it below the pool's `lock_timeout`, section 9), true | - |
| `AFTER_SALES_*` (time limits, poller, refunds, refund gateway, consumer groups), `KAFKA_AFTER_SALES_TOPIC`, `FULFILMENT_LISTENER_CONCURRENCY` | [after-sales configuration](after-sales.md#after-sales-configuration-and-metrics); `FULFILMENT_LISTENER_CONCURRENCY`: section 16 | - |
| `PUSH_FANOUT`, `PUSH_CHANNEL`, `PUSH_STREAM_TIMEOUT`, `PUSH_KEEPALIVE_INTERVAL`, `PUSH_PROBE_INTERVAL`, `PUSH_MAX_STREAMS_PER_USER`, `PUSH_MAX_STREAMS` | `redis`, `onlineorder:push:v1`, 30m, 25s, 30s, 5, 2000 (section 13) | - |

**The session cookie's name.** The ConfigMap names the session cookie `__Host-SESSION`. A browser keeps a cookie with
that prefix only when it is `Secure`, has `Path=/` and no `Domain`, so another host of the same site (a sibling
subdomain) cannot set one for this host, as it can a plain `SESSION` cookie (cookie tossing, docs/correctness.md
"Security and Abuse Controls"). The prefix needs `SESSION_COOKIE_SECURE=true`: the application refuses to start with a
`__Host-` or `__Secure-` name that its other cookie settings break (`SessionCookieCheck`), since browsers would drop
the cookie and every sign-in would leave the user signed out, so local runs over plain HTTP keep `SESSION`; the
`config-lint` job fails when the ConfigMap rendered for staging or prod lacks either setting (it does not look for
a container `env` entry or a Secret key that would override them). The rename signs every user out once, since a pod
reads only the cookie of its own name, and while pods of both releases serve, a user can be asked to sign in more than
once: a sign-in on one release is not seen by the other. The sessions in Redis stay the same (`REDIS_SESSION_NAMESPACE`
does not change), and logout clears both names.

## 5. CI gates

`.github/workflows/ci.yml` (push to master, pull requests, and called by the release):

- `backend-test`: 4 shards, each
  `./gradlew resolveCiDependencies test -PtestShard=i/4 -x buildFrontend -x syncFrontendBuild --no-daemon`
  on its own runner (a round-robin slice of the test classes, `backend/build.gradle`; the classes also run in 2 JVMs
  per runner). Testcontainers suites run on the runner's Docker. JUnit XML and the HTML test report of each shard are
  uploaded as `backend-test-reports-<shard>`, also on failure, and its JaCoCo file as `backend-jacoco-<shard>`.
- `backend-coverage`: downloads the shards' JaCoCo files into `backend/build/jacoco/shards` and runs
  `./gradlew jacocoTestReport jacocoTestCoverageVerification -PjacocoShards -x test ...`. The job summary shows the coverage table;
  the report is uploaded as `backend-coverage-report`.
  - Coverage minimums: 95% lines, 86% branches, one point below the coverage measured with Docker available, rounded
    down (96.5% / 87.4% in 2026-11, after v0.3.0). Without Docker the container suites skip and the verification
    fails; raise the minimums as coverage grows.
- `backend-static`: `./gradlew spotbugsMain ...`; the report is uploaded as `backend-spotbugs-report`.
  - SpotBugs scans production classes; `backend/config/spotbugs/exclude.xml` is the reviewed baseline. Its first entry
    excludes `EI_EXPOSE_REP`/`EI_EXPOSE_REP2` for every class (constructor-injected beans and records carrying
    lists, 46 of the 49 findings at introduction, and any later ones of those two patterns); the other entries are
    pattern + class. New findings of any other pattern fail the build.
- `package-backend`: builds the jar with the embedded frontend, independently of the test jobs.
- `config-lint`: promtool check and rule tests, compose config, dashboard JSON, kustomize + kubeconform for base and
  both overlays (and that staging and prod set `SESSION_COOKIE_NAME=__Host-SESSION` with `SESSION_COOKIE_SECURE=true`,
  section 4), actionlint, that every compose file, rendered with all its profiles, publishes its ports on 127.0.0.1
  only, and that every Dockerfile and compose image is published for linux/amd64 and linux/arm64 (a tag without
  arm64 makes Docker on Apple Silicon fall back to linux/arm/v7, where the JVM fails at startup).
- `frontend-build`: `npm ci`, `npm run typecheck` (strict TypeScript), `npm run lint`, `npm test`, `npm run build`.

The Gradle dependency cache (`~/.gradle/caches`) is kept with `actions/cache`, and only the
`backend-test` shards save it. A cache is saved once per key, from the first job that finishes. A job that does not
resolve the test classpath (SpotBugs is the fastest) would save a cache without the test dependencies, and every shard
would then download them from Maven Central on every run, which answers `429` now and then. So every other Gradle job,
in `ci.yml` and in `codeql.yml`, restores it with `actions/cache/restore`, and a new job does the same (the dependency
graph job of `dependency-review.yml` keeps the cache of `gradle/actions`; `docker-quick-start` runs Gradle inside an
image build, which no cache reaches, so it downloads everything every time). What only those jobs resolve would be missing
from a cache that a test run filled, so every shard runs `resolveCiDependencies` (`backend/build.gradle`) before its
tests: the task downloads the packaged jar's classpath (`org.jetbrains:annotations` is 13.0 there and 17.0.0 on the test
classpath), JaCoCo's report libraries and the SpotBugs engine with its SLF4J provider, and a job that resolves another
configuration which no test run resolves adds it to that task. Checked on a new Gradle home: after a shard's command,
`bootJar`, `jacocoTestReport` and `spotbugsMain` pass with `--offline`, and without the task all three fail there.
`--offline` hides one more request, though: the dependency-management plugin emulated the POMs' exclusions by fetching
every POM again as a file, which a shard's cache held only for the modules of its own classpaths, so online those jobs
still asked Maven Central for three POMs (`annotations-13.0`, `asm-9.8`, `commons-io-2.22.0`) on every run, and a
`429` there once kept `package-backend` waiting 4.5 minutes. `applyMavenExclusions = false` (`backend/build.gradle`)
turns that off; Gradle applies the exclusions itself, and every configuration resolves to the same components and
files. Check such a change online with `--info`: no "Cached resource" or "Downloading" line may follow a shard's
command. The
key is the hash of `backend/*.gradle` and the wrapper properties; when they change, `restore-keys` brings back the
newest earlier cache of the branch or of the default branch, so a job downloads only what changed (on `master` the first
run after such a merge falls back to master's previous cache). A cache is restored only by a step with the same path
list, written the same way, so every step names `/home/runner/.gradle/caches` exactly (the path `setup-java` used, so
the first run of this layout could restore its caches; another spelling starts with no cache). The Gradle distribution
is not cached: the wrapper downloads it from `services.gradle.org` in every Gradle job of `ci.yml` and `codeql.yml`.
`retries=5` and `retryBackOffMs=2000` in `backend/gradle/wrapper/gradle-wrapper.properties` give that download 6
attempts with 2, 4, 8, 16 and 32 s between them, where one failed attempt used to fail the job. Keep each value a bare
integer: the wrapper stops with a `NumberFormatException` on a space or a comment after it. The `wrapper` task keeps
both lines (checked with 9.9.2). The
release's image packages the jar `package-backend` built and runs no Gradle (section 6). `backend/gradle.properties`
raises Gradle's retry of a download that got a `429` from 3 attempts within 3 s to 8 attempts within about four
minutes (`org.gradle.internal.repository.max.tentatives` and `.initial.backoff`, internal properties of Gradle; after a
Gradle upgrade, check they still apply against a server that answers `429`, as done for 9.9.2). A job that fails within
five minutes on `429` or "Could not resolve" from `repo.maven.apache.org` ran no test: rerun the failed job.

Every job of the workflows has `timeout-minutes: 20`, and a new job gets the same line. The exceptions are the jobs
that call a workflow, which cannot carry the key: the release's `ci` job (the six jobs it starts have their own) and
the rehearsal's two jobs (the jobs they start have theirs). The limit counts from the moment a runner starts the job, so the wait for a runner (up to 16 minutes so far) is not part
of it. No job has run longer than about 10 minutes and a test shard takes 2 to 5, so the limit only ends a hung job,
which GitHub would otherwise let run for six hours. A job that hits the limit ends as cancelled, not as failed.

The shards' JaCoCo files and the jar (`onlineorder-bootjar`) are kept for 30 days (`retention-days`; the reports for
14, and the repository's default is 90). GitHub allows a re-run for 30 days, and "Re-run failed jobs" runs only the
failed jobs and what depends on them, so it needs what the other jobs uploaded in the earlier attempt:
`backend-coverage` merges the JaCoCo files of the shards that passed, and the release's `publish-image` takes the
jar. Do not shorten the two. Without the jar `publish-image` fails at "Jar from CI", and without a shard's JaCoCo
file `backend-coverage` fails at "Every shard's coverage data is here": Gradle merges whatever it finds, so with some
files gone the gate would judge a lower number, and with none it would skip the report and the gate and the job would
pass without a check.

Other workflows:

- `codeql.yml`: CodeQL `security-extended` for `java-kotlin` (compiled with Gradle) and `javascript-typescript`, on
  pushes and pull requests. It has no weekly schedule: GitHub turns a scheduled workflow off after 60 days without
  activity, its other triggers included (section 6, the rehearsal).
- `dependency-review.yml`: submits the Gradle dependency graph, then fails pull requests that add dependencies with
  known HIGH or CRITICAL vulnerabilities. Pull requests from forks cannot submit the Gradle graph.
- `docker-quick-start.yml`: runs the README's Docker command on a clean runner, the only build of the root `Dockerfile`
  in any workflow, and checks that the page and the demo restaurants answer and that the application reaches Redis and
  Kafka. It runs for a pull request that changes a file in its `paths` (a new file the image build needs goes there, the
  sources aside) and every Monday, called by the release rehearsal (section 6), because base images and packages change
  without a commit here. It has no schedule of its own, for the reason CodeQL has none.
- Dependabot is off since 2026-11-26: `.github/dependabot.yml` was removed, and its alerts and security updates are
  off in the repository settings. Nothing proposes dependency updates any more; they are made by hand.
  `dependency-review.yml` still fails a pull request that adds a dependency with a known HIGH or CRITICAL
  vulnerability, and the release's image scan still stops a release on a fixable one.

Code scanning results (CodeQL, the release's Trivy SARIF) need a public repository or GitHub Advanced Security.

## 6. Release and deployment

`.github/workflows/release.yml` on a `v*` tag or manual run:

1. `ci`: the whole CI workflow.
2. `publish-image`: builds the image from `backend/Dockerfile` with the jar CI's `package-backend` job built from the
   same commit (artifact `onlineorder-bootjar`), so it runs no Gradle and downloads no Maven dependency (the
   image's runtime stage fetches Ubuntu's package fixes, section 3), runs Trivy
   (`HIGH,CRITICAL`, fixable only, exit code 1; accepted exceptions go in `.trivyignore` with a reason and `exp:` date),
   uploads SARIF, writes an SPDX SBOM as an artifact of the run, then pushes `ghcr.io/<owner>/onlineorder` (tag, semver,
   sha, `latest` on the default branch) with SBOM and provenance attestations, its layers from the scan build in the
   same builder. The release saves no Actions cache (Docker layers or Trivy's database): caches saved under a tag can be
   restored only by that tag, so they took about 2 GB per release of the repository's 10 GB and served no later run. The
   SBOM step sets `upload-release-assets: false`: by default the action also attaches the file to the tag's GitHub
   Release whenever that page exists (made before the run, or before a re-run of it), which the job's token may not do,
   so the step would fail and nothing would be pushed.
3. `deploy-staging` (environment `staging`): runs only when the repository variable `DEPLOY_ENABLED` is `true`
   (Settings > Secrets and variables > Actions > Variables). A job that names an environment records a deployment on
   GitHub when it starts, whether or not it applies anything, so without a cluster the job must not start and the
   release ends with the pushed image. When a `KUBE_CONFIG` secret (base64-encoded kubeconfig) exists, the job pins
   the pushed digest with `kustomize edit set image` and applies `deploy/k8s/overlays/staging`, then waits for the
   rollout. Without the secret it records a notice and succeeds.
4. `deploy-production` (environment `production`, `v*` tags only, after a staging deployment): the same for
   `overlays/prod`. Configure the `production` environment with required reviewers so the job waits for an approval,
   and give it its own `KUBE_CONFIG`.

Every Monday `.github/workflows/release-rehearsal.yml` runs this workflow on `master` as a rehearsal:
CI, the image build, the Trivy gate and the SBOM, but no login to GHCR, no push, no code-scanning upload and no
deployment. It fails as the next release would, for example on a HIGH or CRITICAL vulnerability with a fix in one of
the jar's libraries, before a tag finds it. Trivy knows such a fix only once GitHub has reviewed its advisory, which
can take weeks or months (in December 2026 the Tomcat, pgjdbc and Netty fixes of Spring Boot 4.2.1 were not reviewed
yet), so take each Spring Boot patch release when it ships rather than waiting for the rehearsal to fail. An Ubuntu fix normally does not fail it, since the image build installs
the published ones (section 3); so a green rehearsal says nothing about the image already released, whose packages
are those of the day it was built. GitHub mails a failed scheduled run to whoever last changed the `cron` line. In a
public repository it turns a scheduled workflow off after 60 days without activity, with every other trigger of that
workflow, which is why the schedule is not in `release.yml`: only the rehearsal stops then (Actions > Release
rehearsal > Enable workflow turns it on again). Its other job calls `docker-quick-start.yml` (section 5).

Sessions across a rollout or rollback: pods of the old and the new release run side by side and share Redis.
Sessions are JDK-serialized under a versioned namespace (`onlineorder:session:v2` since Spring Boot 4; Spring Boot
3.5 used `onlineorder:session`), so releases with different session formats ignore each other's sessions instead of
failing to deserialize them (which made Spring Boot 3.5 pods answer every request with an HTML 500). Deploying the
Spring Boot 4 release, or rolling back from it, signs every user out once (JSON `401`, the UI shows the login); during
the rollout a user whose requests alternate between old and new pods is signed out each time. Nothing needs flushing:
the other namespace's keys expire after `SESSION_TIMEOUT` (30m). `RedisSessionFormatTests` fails when an upgrade
changes the classes in a stored session; bump the namespace version then (details in
`docs/spring-boot-4-migration.md`, "Sessions across releases").

`SESSION_TIMEOUT` counts from a session's last signed-in request and, with read replicas, from its last catalog read
that missed the cache, which looks the session up for routing. Nothing else in the page, `/static/**` or the catalog
reads the session (`WebConfig`), so they do not renew it: an open ordering page stays signed in through its
notification read while Auto-refresh is on and its tab is visible, not through menu browsing, and not through the
push stream, which renews it only when it connects and lives 30m (`PUSH_STREAM_TIMEOUT`) like the session.

A session also remembers its login's customer id (`CustomerService.getCustomerIdByEmail`; docs/correctness.md
"Security and Abuse Controls"): two `java.lang.Long` attributes per login,
`io.github.luc1ferxx.foodbank.service.CustomerService.CUSTOMER_ID:<email>` (the id) and
`...CustomerService.CUSTOMER_ID_READ_AT:<email>` (the epoch milliseconds of its database read). They add no class to
a stored session (`RedisSessionFormatTests`), so the namespace stays `v2`, and pods of the previous release ignore
them. A session answers from that id without asking the database for up to 5 minutes after its last database read,
plus however far the clock of the pod that read runs ahead of the answering pod's. So after restoring the database
from a backup (section 19) or recreating it, or after changing a login's email or deleting a customer by hand, keep the
application stopped for 5 minutes or delete the session keys (`onlineorder:session:v2:*` in Redis) before it serves
requests again; otherwise a session can be served as the customer that now holds its old id.

State on 2026-10-16: the image scan found 45 fixable HIGH/CRITICAL findings with Spring Boot 3.5.6, pgjdbc 42.7.7
and the `17.0.20_8` base image; Spring Boot 3.5.16 and patch overrides brought that down to two accepted
spring-webmvc 6.2 exceptions (CVE-2026-47884, CVE-2026-47890), fixed only in Spring Framework 7. Since the Spring
Boot 4.1.1 migration (Spring Framework 7.0.9, see `docs/spring-boot-4-migration.md`) those are fixed and
`.trivyignore` lists nothing. Spring Boot 4.1.1 itself still manages Tomcat 11.0.24 (three CRITICAL, fixed in
11.0.25) and Jackson 3.1.5 / 2.21.5 (five HIGH, fixed in 3.1.7 / 2.21.7), so the patch overrides at the top of
`backend/build.gradle` hold Tomcat at 11.0.27, Jackson 3 at 3.1.7, Jackson 2 (swagger-core's) at 2.21.7 and
lz4-java at 1.11.4; with them Trivy 0.75.0 reports 0 for the ubuntu 24.04 base and 0 for the jars. The overrides pin
versions above what Spring Boot manages: drop each once Spring Boot manages that version or a later one, or it
holds the dependency back. `h2.version` there is not a security patch (H2 2.4.240 regression, see the comment).

Since Spring Boot 4.1.2 (2026-11-26) the Tomcat, Jackson 3 and Jackson 2 overrides and the pgjdbc version are gone:
it manages Tomcat 11.0.27, Jackson 3.1.7 / 2.21.7 and pgjdbc 42.7.14 itself. Spring Boot 4.2.0 (2026-11-26) manages
H2 2.5.252, which no longer has the 2.4.240 regression, so `h2.version` is gone too. Spring Boot 4.2.1 (2026-12-18)
manages Tomcat 11.0.30, pgjdbc 42.7.15 and Netty 4.2.22.Final, with security fixes the scan could not report yet (the
rehearsal paragraph above), and still kafka-clients 4.4.0. What is left is lz4-java
(1.14.1; kafka-clients 4.4.0 still asks for 1.11.2, below the fixed 1.11.4) and, since the scan stopped the v0.1.0
release on 2026-11-26, snappy-java (1.1.10.12; kafka-clients 4.4.0 asks for 1.1.10.7, which has CVE-2026-108106 and
CVE-2026-93451, both HIGH and fixed in 1.1.10.9). Neither codec is in use: no producer sets `compression.type`.

Since 2026-12-18 the image upgrades its Ubuntu packages when it is built (section 3, "Operating-system packages").
Before that the scan would have stopped a release from 2026-12-09 to 2026-12-16 (glibc) and again from 2026-12-17
(shadow), each time on a fix the base tag did not hold yet.

## 7. Schema changes: 64-bit keys and the audit trails

Migrations V7, V7_1 and V7_2 change existing tables. All three run on PostgreSQL and on H2 (the `h2` profile runs
the same list).

**V7, 64-bit keys** (`backend/src/main/java/db/migration/V7__Widen_keys_to_bigint.java`). Every primary key and id
reference of V1-V6 (`orders.customer_id`, `order_items.cart_id`, `deliveries.rider_id`, `dispatch_orders.order_id`,
...) becomes `BIGINT`, and so do the `SERIAL` sequences behind them (`ALTER SEQUENCE ... AS bigint`, catalog only).
It is a Java migration because H2 needs `ALTER COLUMN id SET MAXVALUE` on its identity columns instead. Columns that
are already `BIGINT` are skipped. New tables use `BIGSERIAL` keys and `BIGINT` references. `LargeId*IntegrationTests`
run an order whose ids, and the ids around it, are past 2^31 through checkout, fulfilment and both audit trails;
`KeyWideningMigration*Tests` upgrade a populated V6 database whose orders sequence has run out.

Rollout caveat: on PostgreSQL `ALTER COLUMN ... TYPE bigint` rewrites the table and its indexes under an
`ACCESS EXCLUSIVE` lock (reads and writes wait) and validates the foreign keys that point at it again. Flyway runs V7
in one transaction, so every table stays locked until the whole migration commits. V7 alters each table with one
statement (one rewrite per table), which is fine for empty and small databases. For large tables, widen them online
first ("Widening large tables ahead of V7" below) and let V7 skip them. Either way the release must not run next to
pods of an older version ("Deploying the release with V7-V7_2" below).

How urgent it is: `SELECT sequencename, last_value FROM pg_sequences` against 2,147,483,647. V7 cannot be undone
safely once an id passes that value.

**V7_1, order history.** Adds `orders.updated_at` (backfilled from `created_at`) and `order_status_history`, with one
`SYSTEM`/`backfill` row per existing order. On a large `orders` table, add and backfill `updated_at` in batches
before the deploy: the migration uses `ADD COLUMN IF NOT EXISTS` and only updates rows still `NULL`. `SET NOT NULL`
then scans the table once under a lock; on PostgreSQL 12+ a validated `CHECK (updated_at IS NOT NULL)` added
beforehand lets it skip the scan.

**V7_2, audit log.** A new, empty `audit_log` table; no lock on existing tables.

**V8, staff accounts**, ships in the same release. It adds `merchant_accounts.active`/`updated_at` and
`riders.on_duty` with constant defaults (catalog only on PostgreSQL 11+), `riders.customer_id BIGINT` with a unique
constraint and a foreign key to `customers(id)`, and replaces the riders dispatch index. Both tables hold one row per
merchant or rider, so the locks are short. The no-older-pods rule below covers it too: an older pod ignores
`riders.on_duty` and would assign riders who are off duty.

Neither `order_status_history` nor `audit_log` is deleted by default: both are records to keep. Since V10 a
retention can be set for each (section 9). They grow by one row per status change and per audited admin or staff action. Query them by order
(`idx_order_status_history_order_id_id`), by target or by actor (`idx_audit_log_target_id`, `idx_audit_log_actor_id`).
Each row carries the OpenTelemetry trace id of the request or job that wrote it (`trace_id`, null when no span was
in scope), the same id as the `X-Trace-Id` header and the logs.

### Deploying the release with V7-V7_2

Roll this release out with no pod of an older version running. The Deployment's `RollingUpdate` (`maxSurge: 1`,
`maxUnavailable: 0`) keeps the old pods serving HTTP, consuming Kafka and running the deadline poller while the first
new pod migrates, and that goes wrong twice:

- V7 locks table after table inside one transaction while the old pods hold row locks. Every query on a table it
  waits for queues behind it, and an old transaction that holds a lock V7 still needs while waiting for a table V7
  already locked ends in a deadlock, which can abort the migration.
- After V7_1 commits, the old code keeps changing order status without an `order_status_history` row and without
  moving `orders.updated_at` (its UPDATE does not know the column), and the orders it places get no history at all:
  the V7_1 backfill only covers the orders that existed when it ran, so `GET /orders/{id}/history` returns `[]` for
  them.

Step 1 belongs in the release commit. Staging deploys on its own once the image is published, so scale it down
(step 2) before pushing the tag; scale production down before approving its deployment.

1. Add `"SPRING_FLYWAY_INITSQLS=SET lock_timeout = '10s'"` to the overlay's `configMapGenerator` literals. It only
   applies to Flyway's connections: when another client (a report, a backup, a `psql` session) holds a lock, V7 fails
   and rolls back after 10 s instead of queueing all traffic behind it, and the pod retries on restart. 10 s can stay
   for later releases rolled out the same way, with no old pod serving. A release whose migrations run while pods of
   the previous release serve needs a value below the pool's `lock_timeout` (3 s) instead, since their requests queue
   behind every lock a migration waits for (sections 14 and 15).
2. Scale to zero and wait for the old pods to drain:
   `kubectl -n <ns> scale deployment/onlineorder --replicas=0`, then
   `kubectl -n <ns> wait --for=delete pod -l app.kubernetes.io/name=onlineorder --timeout=120s`. The
   HorizontalPodAutoscaler leaves a Deployment at zero replicas alone until it is scaled up again.
3. Let the release apply the new image (a rollout of zero replicas completes at once), then
   `kubectl -n <ns> scale deployment/onlineorder --replicas=1` and wait until the pod is ready: it runs V7-V7_2 alone.
4. Scale to the HorizontalPodAutoscaler's `minReplicas`; the autoscaler takes over again.
5. Check that every order has a history and that its latest row matches its status. Both counts must be 0, and stay
   0 afterwards:

   ```sql
   SELECT COUNT(*) FROM orders o
   WHERE NOT EXISTS (SELECT 1 FROM order_status_history h WHERE h.order_id = o.id);

   SELECT COUNT(*) FROM orders o
   JOIN LATERAL (SELECT h.to_status FROM order_status_history h WHERE h.order_id = o.id
                 ORDER BY h.id DESC LIMIT 1) latest ON TRUE
   WHERE latest.to_status <> o.status;
   ```

If pods of an older version did run next to the new one (a rolling update happened anyway), run
`backend/src/main/resources/db/ops/repair_order_history.sql` once the rollout has finished (usage in its header). It
adds a `SYSTEM`/`backfill` row for each order without history (`updated_at` = `created_at`, as V7_1) and for each
status change an old pod left out (`updated_at` = the repair time), and a second run changes nothing. Who made those
changes, and when, is lost. `SchemaRolloutPostgresTests` runs it against PostgreSQL.

### Widening large tables ahead of V7

Widen a large table online, one table at a time, before the release; V7 then skips its columns (it only widens
columns that are still `integer`, and the sequence). The procedure drops and recreates every constraint and index on
the swapped columns: PostgreSQL drops each index and constraint that involves a column when the column is dropped,
and the code depends on them. A missing `uk_order_item_cart_menu` shows at once: add-to-cart fails ("there is no unique
or exclusion constraint matching the ON CONFLICT specification"). The ones below do not: their inserts use a
target-less `ON CONFLICT DO NOTHING`, which silently inserts a duplicate when the constraint is gone.

- `uq_idempotency_request`: the first request with an `Idempotency-Key` works; only its repeat goes wrong. A repeated
  checkout, order command or after-sales command finds two rows for its key, answers `500` and is rolled back, so a
  replayed paid checkout creates no second order. A repeated add to the cart is refused with `409 CART_CHANGED`, or
  adds the dish again when the client sent no cart version.
- `uq_delivery_order` (a redelivered `order.accepted` would assign a second rider), `uq_merchant_order_order`,
  `uq_order_deadline_order_type` and `dispatch_orders_pkey`: the consumers' inserts.

So a checkout that works after the swap proves nothing. Compare the constraints with the inventory query
`backend/src/main/resources/db/ops/key_dependents.sql` (steps 0 and 4). `SchemaRolloutPostgresTests` runs the procedure
for `orders` (a key other tables reference) and `idempotency_requests` (a unique constraint an insert relies on).

0. Inventory: `psql -X -A -t -v ON_ERROR_STOP=1 -f backend/src/main/resources/db/ops/key_dependents.sql > before.txt`
   lists every constraint and index on a key column with its definition. The ones that matter for a table are its own
   rows and the foreign keys of other tables that reference it (`REFERENCES orders(id)` for `orders`:
   `fk_history_order`, `fk_notification_order`, `fk_idempotency_order`).
1. Add the new columns (catalog only), for example
   `ALTER TABLE orders ADD COLUMN id_new BIGINT, ADD COLUMN customer_id_new BIGINT, ADD COLUMN restaurant_id_new BIGINT`,
   and a `BEFORE INSERT OR UPDATE` trigger that copies each key column into its `_new` column.
2. Backfill in batches (`UPDATE orders SET id_new = id WHERE id BETWEEN ? AND ? AND id_new IS NULL`; the trigger fills
   the other columns). Then, without a long lock:
   - for each `NOT NULL` column, `ADD CONSTRAINT orders_id_new_not_null CHECK (id_new IS NOT NULL) NOT VALID` and
     `VALIDATE CONSTRAINT` it, so that `SET NOT NULL` in the swap does not scan the table under the lock;
   - for the primary key and for every index and unique constraint of the inventory, the same index on the new
     columns with `CREATE [UNIQUE] INDEX CONCURRENTLY`, the same column order and the same `WHERE` for a partial
     index: `orders_pkey_new ON orders (id_new)`, `idx_orders_customer_created_id_new ON orders (customer_id_new,
     created_at, id_new)`, `uq_idempotency_request_new ON idempotency_requests (customer_id_new, scope,
     idempotency_key)`, ...
3. Swap in one short transaction: `SET LOCAL lock_timeout = '500ms'`, `LOCK TABLE` the table and the tables whose
   foreign keys reference it `IN ACCESS EXCLUSIVE MODE`, then
   - drop the referencing foreign keys of the other tables, then the table's primary key, unique constraints, foreign
     keys and plain indexes on the old columns;
   - drop the trigger: it names the `_new` columns, so after the renames every insert would fail;
   - rename each old column to `<column>_old` and each new one to `<column>`; `SET NOT NULL` on the new ones (the
     validated CHECK skips the scan; drop the CHECK afterwards) and `DROP NOT NULL` on the old ones, which new rows no
     longer fill; move the sequence, which would otherwise be dropped with the old column:
     `ALTER COLUMN id_old DROP DEFAULT`, `ALTER SEQUENCE orders_id_seq AS bigint OWNED BY orders.id`,
     `ALTER COLUMN id SET DEFAULT nextval('orders_id_seq')`;
   - put every inventory entry back under its old name: `ADD CONSTRAINT orders_pkey PRIMARY KEY USING INDEX
     orders_pkey_new`, `ADD CONSTRAINT uq_idempotency_request UNIQUE USING INDEX uq_idempotency_request_new` for each
     unique constraint, `ALTER INDEX idx_orders_customer_created_id_new RENAME TO idx_orders_customer_created_id` for
     each plain index, and each foreign key (the table's own and the referencing ones) with the inventory's definition
     plus `NOT VALID`.

   Every lock the swap waits for queues the requests on that table behind it, while the swap holds the tables it has
   already locked. For `orders` those are four waits, then a fifth on `customers` when it drops `fk_order_customer`,
   and a request can wait through all of them: 500 ms keeps the five below the pool's `lock_timeout` (3 s), so the
   queued requests go through when the swap gives up. `customers` takes more: itself and the five tables whose foreign
   keys reference it (`carts`, `orders`, `order_notifications`, `idempotency_requests`, `merchant_accounts`), six
   waits, so use `400ms` for its swap. Keep the number of waits times the setting below 3 s. A swap that gives up rolls back and is simply run again. A wait
   this short does not get a regular autovacuum of those tables cancelled: PostgreSQL cancels one that blocks a lock
   request only once the request has waited `deadlock_timeout` (1 s by default). So if the swap keeps giving up, look
   for one (`SELECT pid, query FROM pg_stat_activity WHERE backend_type = 'autovacuum worker'`; the query names the
   table) and end it with `SELECT pg_cancel_backend(<pid>)`.
4. `ALTER TABLE ... VALIDATE CONSTRAINT` each of those foreign keys (no write lock). Run the inventory again into
   `after.txt`: `diff before.txt after.txt` must print nothing. Do not skip this: it is what proves that the unique
   constraints above are back, such as
   `idempotency_requests|constraint|uq_idempotency_request|UNIQUE (customer_id, scope, idempotency_key)`. Then drop the
   old columns.

## 8. Event contracts and per-aggregate order (V9-V9_2, V13, V14)

docs/correctness.md "Event contracts" describes the schemas, the validation and the evolution rules; this section is the operator's
side.

**Migrations.** V9 adds `outbox_events.aggregate_sequence` (nullable, no default: catalog only on PostgreSQL) and
`outbox_aggregate_sequences` (one counter per order, delivery and merchant order, kept for good), numbers the events
that are still `PENDING` or `PROCESSING` per aggregate in id order with one `MERGE` and starts each counter after them;
published rows keep `NULL` until the outbox cleanup deletes them. `FAILED` rows from before the upgrade keep `NULL` as
well: they stay what they were, terminal events that hold nothing back (the blocked-aggregate gauges ignore them), so
the upgrade does not stall the orders they belong to. Triage them before or after the upgrade as before (`GET
/admin/outbox/events/failed`, rows with `aggregate_sequence` null); a retry publishes such a row unordered, as before
V9, and its consumers apply it under the out-of-order rules (docs/fulfilment.md "Out-of-order events"). V9_1 builds the unique
partial index `idx_outbox_events_unpublished_aggregate (aggregate_type, aggregate_id, aggregate_sequence) WHERE status
IN ('PENDING', 'PROCESSING', 'FAILED')` on PostgreSQL (H2 only records the version). Like V3 it is a plain `CREATE
INDEX` in Flyway's transaction: it scans the table and blocks outbox writes (checkouts, status changes) meanwhile, about
a second per million rows. V9_2 adds `consumer_aggregate_sequences`, empty. Roll the release out without pods of an
older version (section 7's procedure): an older pod writes events without a sequence (the claim publishes them
unordered) and without schema validation. Pods of this release read events written by older pods (no `sequence`) and the
reverse (older consumers ignore the new field).

**Claim fencing (V13).** V13 adds `outbox_events.claim_token` (nullable, no default: catalog only on PostgreSQL) and
the CHECKs `chk_outbox_events_status` (`PENDING`, `PROCESSING`, `PUBLISHED`, `FAILED`, `ABANDONED`) and
`chk_dead_letter_events_replay_status` (`PENDING`, `REPLAYING`, `REPLAYED`, `REPLAY_FAILED`). Each `ADD CONSTRAINT`
checks the existing rows under the table's `ACCESS EXCLUSIVE` lock, so outbox writes (checkouts, status changes) wait
for the scan of `outbox_events`, about as long as V3's and V9_1's index builds (a second per million rows); published
rows are kept for `app.cleanup.outbox-retention` (7 days). Check first that no row has another status:

```sql
SELECT status, COUNT(*) FROM outbox_events GROUP BY status;
SELECT replay_status, COUNT(*) FROM dead_letter_events GROUP BY replay_status;
```

A claim of this release writes a new token, and its outcome (published, released, retry, failed) changes a row only
while it is still `PROCESSING` under that token: a publisher whose claim expired mid-batch can no longer put an event
that another publisher published back to `PENDING` (sending it again) or make it `FAILED` (blocking its aggregate), nor
release another publisher's claim. Such a late write changes nothing and logs the WARN "Outbox <write> changed n of the
events [ids]; the others were no longer held by this publisher's claim"; several of them mean
`app.outbox.claim-timeout` is too short for the publish timeout (the startup WARN about `claim-timeout` says so too).
While pods of the previous release still run next to this one, their claims write no token and their outcomes stay unfenced, as before: they behave as they do
today, and a row they claimed keeps the token of an earlier claim of this release, if any, so a late write under that
token still applies. The fencing is complete once no older pod publishes.

**Order events v2 and V14.** This release writes the six order events as version 2 (`ORDER_EVENT_VERSION` in
`OrderEventOutboxService`), a `BACKWARD` version that adds the optional `data.order_no`, the order's public number as a
string. V14 adds `merchant_orders.order_no` and `deliveries.order_no` (`BIGINT`, nullable, no default, no foreign key
or unique constraint: catalog only on PostgreSQL, a brief `ACCESS EXCLUSIVE` lock on each table, no rewrite). The
merchant inbox and dispatch store the number with the rows they create and fill it into a row that has none from any
later event that carries it, a stale one included (the number never changes); they never replace one. The merchant
inbox, the rider's deliveries and the admin delivery list return it as `order_no` after `order_id`. Nothing backfills
the existing rows: they keep `NULL`, and the consoles show the order id for them.

Pods of the previous release may run next to this one; the rollout needs no scale to zero:

- A consumer of the previous release knows order events up to v1. `EventContracts.read` checks an event of a newer
  version against the latest version it knows (`EventSchemaRegistry.validate`), so it checks a v2 event against v1,
  which accepts it: the schemas are open and v2 only adds an optional property (`EventSchemaContractTests` checks the
  v2 samples against v1). It then maps the event onto its own payload record, which has no `order_no`; the application
  mapper ignores unknown properties. Nothing is dead-lettered, and `order_no` is dropped there
  (`OrderEventVersionRolloutTests`).
- Producers of the previous release keep writing v1 events, which this release reads as events without a number. An
  inbox row or delivery that a v1 event, or a consumer of the previous release, created has no number until a later v2
  event fills it. The merchant inbox sees every order event, so its open rows fill at the order's next step; dispatch
  only handles `order.accepted` and `order.cancelled`, so such a delivery keeps showing the id unless it is cancelled.
- A rollback leaves the two columns in place: the previous release neither writes nor reads them, and reads the v2
  events still in the outbox, on the topics or among the dead letters as above. Rows it creates meanwhile have no
  number.

Demo runs need none of this: the demo callback `db/demo/afterMigrate__backfill_order_numbers.sql` fills every row that
has none at each start with `db/demo`. To give the open rows of the rollout their numbers at once, an operator may run
this once after the rollout. It reads
`orders` from the fulfilment tables, which the application never does, so it only works while they share one
database (ADR 0001); the open rows are few, but run it in a quiet period:

```sql
UPDATE merchant_orders m SET order_no = o.order_no
FROM orders o
WHERE o.id = m.order_id AND m.order_no IS NULL AND m.status IN ('PAID', 'ACCEPTED', 'PREPARING');
UPDATE deliveries d SET order_no = o.order_no
FROM orders o
WHERE o.id = d.order_id AND d.order_no IS NULL AND d.status IN ('ASSIGNED', 'PICKED_UP');
```

**Topics and `min.insync.replicas`.** At startup the application creates its five topics (by default `order-events`,
`order-events.dlt`, `delivery-events`, `merchant-events` and `after-sales-events`) with `KAFKA_ORDER_TOPIC_REPLICAS`
replicas (3 on Kubernetes) and, from 3 replicas on, `min.insync.replicas=2` (1 below that). The producers send with
`acks=all`, which waits for the in-sync replicas only, so with the broker default of 1 an acknowledged event could sit
on the leader alone and be lost with it. With two of the three replicas down or out of sync, sends fail
(`NOT_ENOUGH_REPLICAS`) and the events stay in the outbox, retried as after any failed publish. KafkaAdmin applies topic
configs only to the topics it creates, so topics that already exist (created by an earlier release or by hand) keep
what they have; set it on them once (`--command-config` holds the client settings of a managed cluster, its SASL
credentials for example):

```sh
for topic in order-events order-events.dlt delivery-events merchant-events after-sales-events; do
  bin/kafka-configs.sh --bootstrap-server "$KAFKA_BOOTSTRAP_SERVERS" --command-config client.properties \
    --entity-type topics --entity-name "$topic" --alter --add-config min.insync.replicas=2
done
bin/kafka-configs.sh --bootstrap-server "$KAFKA_BOOTSTRAP_SERVERS" --command-config client.properties \
  --entity-type topics --entity-name order-events --describe
```

**A blocked aggregate** (`OnlineOrderOutboxAggregatesBlocked`): the publisher only claims the head of each aggregate,
so a `FAILED` event holds back the later events of its order or delivery, on every topic it writes to, until it is
published or abandoned. Find it with `GET /admin/outbox/events/failed` (`aggregate_type`, `aggregate_id`,
`aggregate_sequence`, `last_error`), fix the cause (a broker ACL, a topic that was missing, ...), then
`POST /admin/outbox/events/{id}/retry`: it goes back to `PENDING` with its attempts reset, and the held-back events
follow in order once it is published (within the same publisher run: the publisher claims an aggregate's next event
as soon as the previous one is acknowledged). To see what waits behind it:

```sql
SELECT id, event_type, aggregate_sequence, status
FROM outbox_events
WHERE aggregate_type = 'ORDER' AND aggregate_id = <id> AND status <> 'PUBLISHED'
ORDER BY aggregate_sequence;
```

Never set a held-back event to `PUBLISHED` by hand to skip the failed one: its consumers would then apply the order's
later events without the earlier one.

**An event that can never be published** (the broker will always reject the record, for example one over its size
limit): abandon it as a last resort, with the reason and how its effect is reconciled:

```sh
curl -sf -X POST "$BASE_URL/admin/outbox/events/<id>/abandon" -b "$ADMIN_COOKIE" \
  -H 'Content-Type: application/json' -d '{"reason": "record over the broker limit; order 42 cancelled by hand"}'
```

Only a `FAILED` event can be abandoned. It becomes `ABANDONED` (`onlineorder_outbox_events{status="abandoned"}`): never
published, never retried, never deleted by the outbox cleanup, `last_error` kept, and the audit log has
`outbox_event.abandon` with the reason, the attempts, the error and how many held-back events it released. `ABANDONED`
is outside the statuses the claim waits for, so the aggregate's later events are published next, in order. Its
consumers never receive it: what it would have caused does not happen (a merchant inbox entry for `order.paid`, a
dispatch for `order.accepted`, a completion for `delivery.delivered`, ...), the later events are applied without it,
and the consumers that track sequences only see a gap, which they accept. Reconcile that by hand, typically by
cancelling or completing the order through the admin API. The list of abandoned events:

```sql
SELECT id, aggregate_type, aggregate_id, aggregate_sequence, event_type, last_error, updated_at
FROM outbox_events WHERE status = 'ABANDONED' ORDER BY updated_at;
```

**Schema violations** (`OnlineOrderEventSchemaViolations`):

- `side="producer"`: the application built an event its contract does not allow; the transaction that wrote it was
  rolled back and the request answered 500. The ERROR log line has the event id, type, version and the violations. It
  is a bug in the producer or a schema change that was not published (`event-schemas/catalog.json`).
- `side="consumer"`: a record on the topic does not match its contract (a producer outside this application, a
  hand-made record, a version this instance cannot read). Each consumer group dead-lettered it on the first attempt;
  its `dead_letter_events` row (by `event_id`) has the violations in `error_message`. Replaying it
  (`POST /dead-letters/{id}/replay`) fails the same way until the consumers know its version: deploy them first, then
  replay.

The DLT listener never skips a record, so these records get a row instead of stalling their DLT partition: a tombstone
(no value), with an empty `payload`; one holding U+0000, which PostgreSQL text refuses (SQL state 22021), with U+FFFD in
its place in the payload, key, error, source topic and event id; and an envelope whose `event_id` is longer than the
schema's 200 characters (one of a few kB is too long for its index, SQL state 54000), without an `event_id`, so it is
deduplicated by content like a tombstone or any other payload that is not an envelope.

**Replay upgrade.** Pause operator replays and drain existing sends and their dead letters before replacing
the listeners. Resume once all producers and consumers preserve `onlineorder-dlt-replay`. An untagged
original can update a pending row only before its first replay. Review `dead_letter.failure_ignored` in
`audit_log` for late failures or records that did not match their reference. Compare the send attempt
with `dead_letter_events.replay_attempts` and check each consumer before taking action. The broker
acknowledgment does not confirm downstream success.

**Stale events.** `onlineorder_events_stale_skipped_total{consumer}` rising after a dead-letter replay is expected:
the replayed event was older than what the merchant inbox, dispatch or timeout consumer already applied for the order.
Their positions live in `consumer_aggregate_sequences` and are deleted with `processed_events`
(`app.cleanup.processed-event-retention`).

**Sequence counters.** `outbox_aggregate_sequences` keeps one row per aggregate that ever had an event (about three per
order: the order, its delivery, its merchant order), so it grows with `orders` and nothing deletes it. Its id is drawn
from a sequence on every event (the upsert draws one even when it updates), so ids grow with the number of events;
`BIGINT` leaves ample room. A counter may only be deleted when restarting it at 1 cannot make a consumer skip new events
as stale: the aggregate has no outbox row left that is not `PUBLISHED`, no consumer position in
`consumer_aggregate_sequences`, no stored dead letter, and its last event is older than the longest of
`app.cleanup.outbox-retention`, `app.cleanup.processed-event-retention` and `app.cleanup.dead-letter-retention`. There
is no cleanup job for it yet; archive or partition it together with `orders` when that becomes necessary.

**A large outbox table.** Published events stay for `app.cleanup.outbox-retention` (7 days), so the table is mostly
`PUBLISHED` rows. Its regular queries were measured on 500,000 of them (PostgreSQL 16.15, payloads of about 600
bytes, each statement prepared as the JDBC driver prepares it, three runs each; custom plans, which PostgreSQL's
default `plan_cache_mode` used throughout, and the generic plans of the deletes gave the same picture), before and
after this change. The cleanup was measured with the claim's 100,000 pending events still in the table, so the old
delete read 600,000 rows:

| Query | Before | After |
| --- | --- | --- |
| The claim of 200, statistics gathered while nothing was pending, behind 2,000 / 10,000 / 100,000 pending events | 51-59 / 226-234 / 3,539-3,546 ms | 0.34-0.40 / 0.34-0.41 / 0.41-0.52 ms |
| The claim with nothing pending, or behind 100,000 after `ANALYZE` | 0.03-0.05 / 0.43-0.52 ms | 0.02-0.04 / 0.41-0.48 ms |
| The hourly cleanup when an hour of events (1,489) expired | 66-79 ms | 1.6-2.3 ms |
| The same cleanup right after another pod's run, nothing left to delete | 63-72 ms | 0.01-0.09 ms |
| A cleanup batch of 5,000 (half the table expired) | 5.1-7.8 ms | 5.0-6.0 ms |
| The `published` series of `onlineorder_outbox_events`, per scrape | 11-30 ms | removed |

Auto-analyze refreshes a table's statistics once about a tenth of it changed, so after a quiet period the planner
believes nothing is pending, and a backlog that builds up (a Kafka outage, a publisher that was down) stays invisible
to it for a while. It then ran the claim's `NOT EXISTS` as a nested-loop anti-join that reads every unpublished index
entry for each candidate: the larger the backlog, the slower each claim and the slower the backlog drained, until the
next auto-analyze. `OFFSET 0 ROWS` at the end of the subquery keeps it a probe of the head index per candidate,
whatever the statistics say (`OutboxAggregateSequenceMigrationTests`). The cleanup filters on `updated_at`, which the
publisher writes with the same value as `published_at` and which `idx_outbox_events_status_updated_id` holds, instead
of on `published_at` alone, which no index holds: every pod runs it hourly on its own schedule, and a run finds only
what expired since the previous run on any pod, at most about an hour of events (`OutboxCleanupQueryPlanTests`).
Leave PostgreSQL's `plan_cache_mode` at its default `auto`: the claim's statuses are parameters, so its generic plan
cannot use the partial index over unpublished ids and reads the published rows (84-198 ms here), while `auto` planned
it per execution in every state measured, from an idle outbox to one that was all pending.

**Mirroring the schemas into a schema registry.** The application validates against the schemas it ships and needs no
registry. To make them discoverable for other teams, publish each file under a subject per event type, for example
`order-events-order.paid`, with its `$id` as the reference name, from CI after the release:

```sh
# Confluent Schema Registry (JSON Schema support)
curl -sf -X POST "$REGISTRY/subjects/order-events-order.paid/versions" \
  -H 'Content-Type: application/vnd.schemaregistry.v1+json' \
  -d "$(jq -n --rawfile s backend/src/main/resources/event-schemas/order-events/order.paid/v1.json \
        '{schemaType: "JSON", schema: $s}')"
# Apicurio Registry 3
curl -sf -X POST "$REGISTRY/apis/registry/v3/groups/onlineorder/artifacts" -H 'Content-Type: application/json' \
  -d "$(jq -n --rawfile s backend/src/main/resources/event-schemas/order-events/order.paid/v1.json \
        '{artifactId: "order-events-order.paid", artifactType: "JSON", firstVersion: {content: {content: $s, contentType: "application/json"}}}')"
```

Publish `common/` first (the event schemas `$ref` it; register it as a reference) and set the subject's compatibility
to `FULL_TRANSITIVE` (Confluent) or the `COMPATIBILITY` rule `FULL_TRANSITIVE` (Apicurio): a `BACKWARD` version here is
compatible both ways with the earlier versions of its major line, as `EventSchemaContractTests` checks. A `BREAKING`
version starts a new major line, so register it under a new subject (`order-events-order.paid-v2`) instead of
loosening the rule. Records stay plain JSON without a registry schema id, so consumers keep working whether or
not a registry is there.

## 9. Data tier: monthly partitions, order numbers and worker ids

Migrations V10, V10_1 and V10_2 (Java migrations in `backend/src/main/java/db/migration`) prepare the database for
growth without sharding it; the sharding plan, and why it waits, is
[docs/adr/0001-order-sharding.md](adr/0001-order-sharding.md). They run on PostgreSQL and H2; only V10 differs.

### Monthly partitions (V10)

On PostgreSQL these append-only tables are range-partitioned by month:

| Table | Partition column | Retention | Default |
| --- | --- | --- | --- |
| `processed_events` | `processed_at` | `CLEANUP_PROCESSED_EVENT_RETENTION` | 14d |
| `audit_log` | `occurred_at` | `CLEANUP_AUDIT_LOG_RETENTION` | 0d: kept forever |
| `order_status_history` | `occurred_at` | `CLEANUP_ORDER_STATUS_HISTORY_RETENTION` | 0d: kept forever |

Partitions are named `<table>_pYYYY_MM` and cover `[first of the month, first of the next month)` of the column, in
the time the application writes (`LocalDateTime.now()`, UTC: section 3); `<table>_default` takes rows
outside every partition. V10 copies each table into its partitioned replacement with its ids, keys, checks, the
history's foreign key to `orders` and the indexes, and creates the months that have rows, the current month and the
next three. H2 keeps plain tables (the `h2` profile deletes rows instead). `outbox_events` is not partitioned yet; it
is the next candidate (partition by `created_at`, drop published months). `order_notifications` is append-only too and
is neither partitioned nor cleaned up: a completed order leaves about 7 rows, more with a refund request, of about 300
bytes each with indexes.

What partitioning changes, because a primary key or unique constraint of a partitioned table must contain the
partition column:

- The primary keys are `(id, occurred_at)` / `(id, processed_at)`. Ids still come from one sequence per table and stay
  unique; nothing references these tables by id.
- `processed_events` no longer has `UNIQUE (consumer_name, dedup_key)` across the table: the same event processed
  again in a later month (a dead letter replayed weeks later) would land in another partition. Every consumer's mark
  goes through `ProcessedEventRepository.insertIfAbsent` (`ProcessedEventDedupImpl`), which takes
  `pg_advisory_xact_lock` on the key in the consumer's transaction and inserts only if no partition has the key; a
  second delivery waits for the first transaction and then sees its row, as with a unique index. Each partition also
  has `UNIQUE (consumer_name, dedup_key)` (`<partition>_dedup_key`), which serves that lookup and rejects a duplicate
  within a month at the database level. `ProcessedEventDedupAcrossPartitionsPostgresTests` covers replays across
  months, concurrent deliveries (also two that fall into different months, which only the advisory lock keeps apart),
  waiting and rollback.
- Queries that do not filter on the partition column probe every partition. `GET /orders/{id}/history` filters on the
  order's creation time (minus a day of clock skew), so it skips the months before the order.

`PartitionMaintenanceService` runs hourly (`PARTITIONS_FIXED_DELAY_MS`, first run a minute after start) on every
instance; each step takes `pg_try_advisory_xact_lock` for its table, so one instance does the work and the others
skip. It keeps the current month and `PARTITIONS_MONTHS_AHEAD` (3, at least 2) months ahead, moving rows that already
sit in the default partition into a new month's partition; gives every `processed_events` partition its dedup index;
and, when `CLEANUP_ENABLED=true`, drops every partition whose upper bound is older than the table's retention and
deletes expired rows from the default partition in batches. A row is kept for at least its retention and at most a
month longer. Creating or dropping a partition takes its table locks before any DDL, in the order the application
takes them: for a new `order_status_history` partition first `orders` (SHARE ROW EXCLUSIVE, for the foreign key),
then the parent table alone and its default partition (ACCESS EXCLUSIVE). Reads and writes of the table wait for a
moment; when rows move out of the default partition they wait until the move commits, then go to the new partition,
so a row written meanwhile is neither lost nor left in the default partition, and the job cannot deadlock with a
status change that holds its order. `PARTITIONS_LOCK_TIMEOUT` (1s) bounds each of these waits, so a step gives up
instead of queueing every insert behind a long-running query, and the next run retries. Keep it below the pool's
`lock_timeout` (3 s, `DATABASE_LOCK_TIMEOUT_MS`): while the job waits for a lock, later requests that conflict with it
queue behind the job's (for ACCESS EXCLUSIVE reads and writes of the table, for `orders` writes), so with a setting at
or above the pool's they can fail first, with `55P03` (a `503` for a request, section 1). The waits add up for a new
`order_status_history` partition, which holds each lock it got while it waits for the next: a write of `orders` can
wait through all three, up to about three times the setting.
`MaintenanceCleanupService` skips the partitioned tables. Turning `PARTITIONS_MAINTENANCE_ENABLED` off also stops
retention for them.

Alerts and what to do:

- `OnlineOrderPartitionsAheadLow` (fewer than 2 future partitions for 1h) / `OnlineOrderPartitionsAheadMissing` (none,
  10m; next month's rows would land in the default partition): find "Partition maintenance of ... failed" in the logs
  (`onlineorder_partitions_maintenance_failures_total`). A lock timeout passes with the next run; a permission error
  means the database user does not own the table (creating and dropping partitions needs ownership). To bridge by hand,
  do what the job does, in one transaction that bounds each lock wait and, for `order_status_history`, locks `orders`
  first (a wait that times out fails the transaction and creates nothing; run it again):

  ```sql
  BEGIN;
  SET LOCAL lock_timeout = '1s';                          -- below the pool's 3 s, like PARTITIONS_LOCK_TIMEOUT
  LOCK TABLE orders IN SHARE ROW EXCLUSIVE MODE;          -- order_status_history only
  CREATE TABLE processed_events_p2027_02 PARTITION OF processed_events
      FOR VALUES FROM ('2027-02-01 00:00:00') TO ('2027-03-01 00:00:00');
  CREATE UNIQUE INDEX processed_events_p2027_02_dedup_key
      ON processed_events_p2027_02 (consumer_name, dedup_key);  -- processed_events only
  COMMIT;
  ```

- `OnlineOrderPartitionDefaultRows`: rows outside every partition, usually from a wrong clock (far past or future) or
  a month the job missed. The job moves them when it creates their month; rows of a month it will not create (the
  past) stay until the retention deletes them. To give a past month its partition by hand, do what the job does, in
  one transaction and in this order (a copy followed by a separate delete, without the locks, deletes rows that other
  transactions commit in between):

  ```sql
  BEGIN;
  SET LOCAL lock_timeout = '1s';                          -- below the pool's 3 s, like PARTITIONS_LOCK_TIMEOUT
  LOCK TABLE orders IN SHARE ROW EXCLUSIVE MODE;          -- order_status_history only
  LOCK TABLE ONLY audit_log IN ACCESS EXCLUSIVE MODE;
  LOCK TABLE audit_log_default IN ACCESS EXCLUSIVE MODE;
  CREATE TABLE audit_log_p2026_01 (LIKE audit_log INCLUDING DEFAULTS INCLUDING CONSTRAINTS);
  WITH moved AS (
      DELETE FROM audit_log_default
      WHERE occurred_at >= '2026-01-01 00:00:00' AND occurred_at < '2026-02-01 00:00:00'
      RETURNING *
  )
  INSERT INTO audit_log_p2026_01 SELECT * FROM moved;
  ALTER TABLE audit_log ATTACH PARTITION audit_log_p2026_01
      FOR VALUES FROM ('2026-01-01 00:00:00') TO ('2026-02-01 00:00:00');
  COMMIT;
  ```

Rollout and large tables: V10 copies the three tables inside Flyway's transaction and holds an ACCESS EXCLUSIVE lock
on each until the migration commits, so checkouts, status changes and consumers wait for it. Measured on PostgreSQL 16
in Docker on a laptop: 900k rows (200k history, 200k audit, 500k processed events) in 2.7 s. For a large table, partition it by hand ahead of the release; V10 skips tables that are already
partitioned. The outline (not exercised by the test suite): add `CHECK (<column> < '<first of next month>') NOT VALID`
and validate it, build `UNIQUE (id, <column>)` with `CREATE UNIQUE INDEX CONCURRENTLY`, then in one short
transaction rename the table to `<table>_legacy`, create the partitioned table as V10 does (same columns, primary key
`(id, <column>)`, the sequence moved over), attach `<table>_legacy` `FOR VALUES FROM (MINVALUE) TO ('<first of next
month>')` (the validated check lets the attach skip its scan), and create the next months and the default
partition. Retention later drops the legacy partition as a whole once its upper bound is past the retention. For
`processed_events`, rename the legacy table's unique index to `processed_events_legacy_dedup_key`, so the job does not
build a second one.

### Order numbers (V10_1)

`orders.order_no` (`BIGINT NOT NULL`, `uq_orders_order_no`) is the public order number: a 64-bit Snowflake id
(`SnowflakeIdGenerator`: 41 bits of milliseconds since 2020-01-01, 10 bits of worker id, 12 bits of sequence starting
at a random value below 2048 each millisecond). Checkout assigns it (`OrderNumberCallback`, on the insert of a new
order); the order APIs return it as `order_no`, a JSON string because JavaScript numbers lose digits past 2^53;
notifications name the order by it, and so does the customer UI (`orderLabel` in `frontend/src/lib/labels.ts`; the
merchant and rider consoles show the copy that the order events bring to their tables since V14, section 8, and the
internal id for rows without one, see docs/limitations.md "Honest Boundaries"). The internal `id` stays the key of
every table and API path. Order numbers do not
reveal how many orders exist, but they are not secrets: every endpoint still checks who may read the order.

V10_1 numbers the existing orders in id order from their `created_at`, with worker id 1023, which no running instance
uses, so backfilled and live numbers cannot collide. It updates every order row in batches of 1,000 inside Flyway's
transaction (200k orders in 4.5 s in the same setup, holding their row locks until the commit); on a very large
`orders` table run the release in a quiet period. Like V7-V7_2 it must not run next to
pods of an older version: those insert orders without a number, which `order_no NOT NULL` rejects (follow "Deploying
the release with V7-V7_2" in section 7). An insert by hand must set `order_no` too.

### Worker ids (V10_2)

Every instance that issues order numbers at the same time needs its own worker id (0-1022); two instances with the
same id can produce the same number, and checkout then fails on `uq_orders_order_no` instead of creating a duplicate.

| `APP_IDS_WORKER_ID_SOURCE` | Worker id | Use |
| --- | --- | --- |
| `static` (default) | `APP_IDS_WORKER_ID` (default 0) | one local instance, tests, the `h2` profile; a StatefulSet that sets `APP_IDS_WORKER_ID` from its pod index (`fieldRef: metadata.labels['apps.kubernetes.io/pod-index']`, Kubernetes 1.28+) |
| `lease` | leased from `snowflake_worker_leases` | the Kubernetes Deployment (ConfigMap): pods come and go with rollouts and the autoscaler and have no stable ordinal |

Lease mode (`WorkerIdLeaseManager`, PostgreSQL only): on start the pod claims the lowest free row (`FOR UPDATE SKIP
LOCKED`) and holds it for `APP_IDS_LEASE_TTL` (60s) of database time, renewed every `APP_IDS_LEASE_RENEW_INTERVAL`
(15s) on a thread of its own; a graceful shutdown releases the row after the web server and the Kafka listeners have
stopped, a crashed pod's row is free after the TTL. If no row is free the pod does not start. Each row also stores
`issued_until_ms`, a bound on the timestamps of the ids issued under it: the holder never issues past it and raises it
only after the database has stored the new value, and the next holder starts after it (waiting up to one TTL if its
clock is behind). A free row whose bound is more than one TTL ahead of the pod's clock (its last holder's clock ran
fast) is claimed only when no other row is free, and then handed back with a start failure; otherwise the pod takes
the next free row. So a pod that stalls past its lease cannot collide with the pod that took its worker id over, and a
pod that cannot renew (database unreachable) stops issuing about one TTL after its last renewal: checkout answers
`503 SERVICE_UNAVAILABLE` until the database is back. A renewal that finds the row taken over leases another one
(`onlineorder_ids_lease_lost_total`).

Clock steps: the generator never reuses a timestamp. A step back of up to `APP_IDS_MAX_CLOCK_BACKWARD` (50ms) is waited
out; a larger one makes checkout answer 503 until the clock has caught up
(`onlineorder_ids_clock_backward_total{outcome="refused"}`). Keep the nodes on NTP with slewing.

Inspect the leases with `SELECT worker_id, owner, lease_until, issued_until_ms FROM snowflake_worker_leases WHERE owner
IS NOT NULL ORDER BY worker_id`. Several clusters sharing one database share the table as well; clusters with their
own databases but one Kafka topology and shared order numbers would need disjoint static ranges instead.

### Query times at 2,000,000 orders

Measured on 2026-12-22 on PostgreSQL 16 with generated data: 2,000,000 orders of 300,000 customers at 1,000
restaurants, 7.95 million history rows, 6.0 million notifications and 1.98 million deliveries, 8.4 GB in all. One
restaurant had 100,000 of the orders, one customer 5,000 and one rider 50,000 deliveries. The orders are spread evenly
over two years, 114 an hour, and no event was waiting in the outbox: the pollers, the monitors and the cleanups depend
on that, not on the total (the receipt monitor took 7 ms at 10 orders a second, section 17). Of the statements the
application runs on PostgreSQL, 173, among them all 149 written in `@Query`, were prepared, executed 3 to 9 times and
then timed with `EXPLAIN (ANALYZE)`, in two runs. The admin's delivery list, changed since, and checkout's payment
insert, missing from both runs, were timed on a third load (under 0.1 ms each):

| Statement | Average owner | Largest owner |
| --- | --- | --- |
| 170 of the 173, checkout, the pollers, the monitors and every list but one among them | under 0.3 ms | under 0.5 ms unless a row below says more; 1.9-2.1 ms to mark a full claim of 200 outbox events |
| A customer's order page: the orders, then their lines | 0.02 ms each | 0.02 ms, then 0.06-0.2 ms |
| A merchant's queue, its pages and its waiting count | 0.01-0.03 ms | 0.01-0.03 ms |
| A customer's orders that may still be refunded (`GET /after-sales/cases`) | 0.03 ms | 1.0-2.2 ms |
| A rider's Delivered list, 4,756 and 50,000 deliveries | 2.0-2.2 ms | 25-26 ms; 0.1-1 s on a first read |
| Hourly cleanup of idempotency records (220-470 of 32,880 rows) | 3.6-4.1 ms | |
| Hourly cleanup of published outbox rows (250-690 rows) | 0.3-0.9 ms | |

These are execution times on a laptop, without planning, on one connection, with the pages a statement reads in memory
(not the whole database: the container had 3 GB), autovacuum and `fsync` off and every write rolled back, so no commit
is in them. They show that the indexes serve the statements at this size, not what a loaded server answers in. The
cleanup of idempotency records has no index to use: it reads its whole table, three days of records. The largest tables
were `order_notifications` (1,564 MB with its indexes), `order_status_history` (1,514 MB), `merchant_orders` (1,084 MB)
and `order_history_items` (1,021 MB); `orders` itself took 562 MB.

## 10. Money with currency (V11)

V11 (`backend/src/main/java/db/migration/V11__Money_with_currency.java`) gives every amount a currency and a fixed
scale; docs/correctness.md "Money and currency" has the model. It creates the `currencies` reference table, adds
`currency CHAR(3) NOT NULL DEFAULT 'USD'` (checked to be three upper-case letters) to `restaurants`, `menu_items`,
`carts`, `order_items`, `orders`, `order_history_items` and `merchant_orders`, turns every amount into `NUMERIC(12,2)`
with a non-negative check, makes `restaurants.currency` reference `currencies`, and adds the composite keys that tie a
menu item to its restaurant's currency and a cart line to its menu item's and its cart's.

**Supported currencies.** `currencies (code, minor_units)` holds the currencies the `Money` type accepts, with their
ISO 4217 minor units: USD, EUR, GBP, CHF, CAD, AUD, NZD, SEK, NOK, DKK, PLN, CZK, HUF, CNY, HKD, SGD, TWD, INR, THB,
MXN, BRL, ZAR and AED (2), JPY and KRW (0). A restaurant can only use one of them, and a menu item in JPY or KRW only
a whole price (`chk_menu_item_price_minor_units`), so no row created by SQL can make add-to-cart or checkout fail
inside `Money`. Codes `Money` rejects cannot be added either: the table only takes 2 minor units, or 0 for JPY and
KRW, so BHD or KWD (3), XAU or XXX (none) and invented codes stay out. To support another currency, add a migration
that inserts its row with the minor units `java.util.Currency#getDefaultFractionDigits` reports; one without minor
units (VND, CLP, ...) also has to replace `chk_currency_minor_units` and `chk_menu_item_price_minor_units`, which
name JPY and KRW. `MoneyCurrencyMigration*Tests` check every row against `Money`.

**Data check.** V11 first checks every existing amount, unit prices (`menu_items`, `order_items`,
`order_history_items`) and totals (`carts`, `orders`, `merchant_orders`) alike, and stops before changing anything
when one has more than two decimal places or exceeds 9,999,999,999.99. The error names each such column with its row
count and the ids of its first ten rows. V11 never rounds an amount: the previous releases stored prices as given and
summed totals exactly in `NUMERIC`, so an amount with sub-cent digits was edited by hand or is otherwise
inconsistent. Find the rows, decide the right value (for a total, usually the sum of its lines), fix them, and start
the release again (on PostgreSQL the failed migration rolled back completely).

```sql
SELECT 'menu_items' AS source, id, price AS amount FROM menu_items
WHERE price <> ROUND(price, 2) OR ABS(price) > 9999999999.99
UNION ALL
SELECT 'order_items', id, price FROM order_items WHERE price <> ROUND(price, 2) OR ABS(price) > 9999999999.99
UNION ALL
SELECT 'order_history_items', id, price FROM order_history_items
WHERE price <> ROUND(price, 2) OR ABS(price) > 9999999999.99
UNION ALL
SELECT 'carts', id, total_price FROM carts WHERE total_price <> ROUND(total_price, 2) OR ABS(total_price) > 9999999999.99
UNION ALL
SELECT 'orders', id, total_price FROM orders WHERE total_price <> ROUND(total_price, 2) OR ABS(total_price) > 9999999999.99
UNION ALL
SELECT 'merchant_orders', id, total_price FROM merchant_orders
WHERE total_price <> ROUND(total_price, 2) OR ABS(total_price) > 9999999999.99;

-- An order's total against the sum of its lines (a cart's: SUM over order_items with cart_id = carts.id).
SELECT o.id, o.total_price, SUM(i.price * i.quantity) AS lines_total
FROM orders o JOIN order_history_items i ON i.order_id = o.id
GROUP BY o.id, o.total_price
HAVING o.total_price <> SUM(i.price * i.quantity);
```

**Locks.** On PostgreSQL V11 starts with one `LOCK TABLE restaurants, menu_items, carts, order_items, orders,
order_history_items, merchant_orders IN ACCESS EXCLUSIVE MODE`, before the data check, so that no row changes between
the check and the type change; reads and writes on those tables wait from then until V11 commits. Changing `NUMERIC`
to `NUMERIC(12,2)` then rewrites the six tables with an amount, and the new checks and keys scan them again; adding
the currency columns themselves is catalog-only. `LOCK TABLE` still takes the locks one table at a time, in that
order. With a `lock_timeout` (rollout step 1) a lock that another session holds makes V11 fail after the timeout and
roll back, releasing the tables it already had, before it has changed anything; the pod retries when it restarts
(`MoneyCurrencyMigrationPostgresTests`). Without one, V11 waits, and all traffic on the tables it has locked queues
behind it.

The migration must also finish within the pod's startup allowance (`startupProbe`: 36 failures x 5 s, about three
minutes). A pod killed during V11 rolls it back and the next pod starts over, so a rewrite that takes longer never
completes. Time V11 against a restored copy of production first (sizes:
`SELECT relname, pg_size_pretty(pg_total_relation_size(oid)) FROM pg_class WHERE relname IN ('orders',
'order_history_items', 'order_items', 'merchant_orders')`); if it takes more than about two minutes, raise the
overlay's `startupProbe.failureThreshold` for this release and plan a maintenance window.

**Rollout.** Roll V11 out like V7: no pod of the previous release may run next to it. Follow steps 1-4 of "Deploying
the release with V7-V7_2" (`SPRING_FLYWAY_INITSQLS` with a `lock_timeout`, scale to zero, one replica that migrates
alone, then the autoscaler's `minReplicas`). Under the default `RollingUpdate` the old pods keep serving while V11
runs, and that goes wrong:

- Deadlock: an old pod's add-to-cart locks the cart row (`FOR UPDATE`) and then reads `menu_items`, while V11 holds
  `menu_items` and waits for `carts`. PostgreSQL aborts one of the two, the customer's request or the migration.
- Queueing: while V11 waits for or holds its locks, every request on those seven tables waits too.
- After V11 commits, the old pods' server-side prepared statements on the altered tables fail once per connection
  ("cached plan must not change result type").

A rollback to the previous release after V11 works while every restaurant prices in USD (it writes no currency, and
the defaults are USD). It would refuse cart lines of a restaurant in another currency and check such carts out as USD
orders, so add the first such restaurant only once a rollback past this release is no longer planned. The catalog
caches moved to key version `v2`, so the two releases never share entries, and the previous release ignores the new
`data.currency` of order events (consumers of this release read an event without one as USD).

**A restaurant in another currency.** There is no API to create restaurants: insert it with a `currency` from the
`currencies` table, and its menu items with the same `currency` (the composite key refuses another) and, for JPY or
KRW, whole prices. A restaurant's currency cannot change while it has menu items, and a cart's not while it has
lines; repricing a restaurant into another currency means replacing its menu items, and carts that hold them must be
emptied first.

## 11. Read replicas

Read/write splitting onto PostgreSQL streaming replicas (hot standbys), in
`backend/src/main/java/io/github/luc1ferxx/foodbank/datasource/`. It is off unless `DATABASE_REPLICA_URLS` lists a
replica: then nothing of it exists and every statement uses the single primary pool, as before. Local runs, tests and
the base Kubernetes manifests leave it off; the staging and prod overlays turn it on.

### What reads a replica

The application's `DataSource` becomes `LazyConnectionDataSourceProxy -> ReadWriteRoutingDataSource -> primary pool |
replica pools`. A transaction manager asks for its connection when the transaction begins, before Spring marks it
read-only; the lazy proxy defers the physical connection to the first statement, when `ReplicaRouter` decides:

- **Replica**: a read-only transaction declared by application code, `@Transactional(readOnly = true)` on a service
  method or `ReadOnlyTransactions.read(...)`. These are deliberately chosen read paths: catalog loads behind the cache
  (cache misses only; a hit opens no transaction), `GET /cart` (the cart, its lines and their menu items in one
  transaction), `GET /orders`, `GET /orders/{id}/history`, `GET /notifications`, the merchant inbox
  (`GET /merchant/orders`), the rider's deliveries (`GET /rider/deliveries`), the admin lists (`/admin/audit-log`,
  `/admin/merchants`, `/admin/riders`, `/admin/deliveries`) and the after-sales reads (`GET /after-sales/cases`,
  `/after-sales/cases/{caseId}`, `/merchant/after-sales`, `/admin/after-sales`, `/admin/after-sales/{caseId}`,
  `/admin/refunds`; section 12). The merchant's and rider's active check runs before the read-only part, outside it,
  so a deactivation takes effect on the next request whatever the lag.
- **Primary**: everything else. Write transactions and everything in them: row locks (`FOR UPDATE`), idempotency
  checks, outbox claims and publishing, consumers, the deadline poller, DLT replay. Statements outside a transaction:
  login (`JdbcUserDetailsManager`), the customer lookup by email (a session's request does it when the session holds
  no customer id yet or the id it remembers is 5 minutes old, `CustomerService.getCustomerIdByEmail`; `GET /me` and
  the opening of a push stream do it every time), the health check, the outbox metrics. Spring Data's implicit
  read-only transactions around CRUD finders called outside a transaction (`findById`, `existsById`, `findAll*`,
  `count`): the router recognises them by transaction name, so a stray finder in write-path code never reads a
  lagging replica. Flyway migrates the primary over its own unpooled connections. Spring Session lives in Redis and
  never touches the database. The failed-outbox list (`GET /admin/outbox/events/failed`) and the dead-letter replay
  stay on the primary too: they are the tools to repair exactly that state.

Why locks, idempotency and claims never go to a replica: a standby cannot take row locks or write at all, and a
decision taken on data up to `max-lag` old (is this idempotency key used? is this order still `PAID`? is this outbox
event still `PENDING`?) would be wrong. Each of them runs inside the write transaction that acts on it, on the primary.
A write or `SELECT ... FOR UPDATE` that slips into a read-only transaction fails loudly (PostgreSQL rejects it in a
read-only transaction, on the primary as on a standby) instead of silently reading stale data.

### Read-your-writes

After a request commits a write transaction (`ReadYourWritesTracker`, a `TransactionExecutionListener`), the time is
stored in the HTTP session and on the request. For `sticky-window` after that, the session's read-only transactions
use the primary. The session lives in Redis, so the window holds on every pod. Writes outside an HTTP request
(consumers, pollers) have no session; reads by other sessions (other users, or the same user signed in elsewhere) are
eventually consistent, at most `max-lag` behind (see the lag guard). Keep `sticky-window` above `max-lag`, with a
margin for clock differences between pods (the window is measured on the wall clock of two pods); the application
logs a warning at start-up when it is not. If the session cannot be read (Redis down or hung), the request's reads
use the primary after that one failed lookup, and a write whose window cannot be stored still succeeds. During such
an outage a signed-in user's public reads keep working: a catalog read that misses the cache waits for that one
lookup and reads the primary (`ReadReplicaSessionStoreOutageTests`), and nothing else in a public read looks the
session up (`WebConfig`). The user's other requests are answered `503` (section 1, "Logs"), with or without replicas;
requests without a session cookie never touch Redis for routing.

Reads do not go backwards within a request: its first replica-eligible read picks a replica and the request keeps
it; if that replica drops out, or a read of the request had to use the primary, the rest of the request reads the
primary, never another replica that could be further behind (the catalog's existence check and the menu load it
guards, for example). A request with a session cookie picks its replica from the cookie, so a session's polls keep
reading one replica while it stays routable. Across requests, reads can still go back by up to `max-lag` when a
session's replica drops out and it moves to another (or that replica returns).

### Lag guard

`ReplicaLagMonitor` checks each replica every `lag-check-interval` on a thread of its own, so a slow or hung replica
delays only its own checks, over its own connections (one to the primary, shared, and one per replica, with the pools'
driver properties and `lag-check-timeout` as connect and socket timeout; outside the pools, so a saturated primary pool
or a hung replica cannot stall it). Each check samples the primary's `pg_current_wal_lsn()`, taking the time just
before, then the replica's `pg_is_in_recovery()` and `pg_last_wal_replay_lsn()`. Every transaction committed before a
sample's time is at or below its position, so a replica that has replayed up to a sample's position has everything
committed before that sample was taken: its data is at most that old. This needs no clock sync between the servers,
and an idle primary's replica is not reported as minutes behind, as `now() - pg_last_xact_replay_timestamp()` would.

Routability is a deadline evaluated on every read, not a verdict kept until the next check: a replica gets reads only
while the last check found it a reachable standby and its data is still less than `max-lag` old now. A replica whose
replay stalls therefore drops out exactly `max-lag` after the last moment it was known to be current, however slow or
stuck the monitor is, and every replica read sees everything committed `max-lag` before it started. The price is
granularity: a replica is only known to be as current as the previous primary sample it has replayed, so under write
load it stays routable while it replays less than `max-lag - 2 x lag-check-interval` behind (1s with the defaults; the
application warns at start-up when `max-lag` is not above twice the interval). A new replica, or one back from an
outage, under write load is routable from its second check. State changes found by a check are logged ("Read replica
replica-1 gets no reads, they go to the primary: LAGGING (data up to 2.400s old, max-lag 2.000s)", "... is routable
again"); a deadline passing between two checks is not.

| Setting (`app.datasource.replica.*`) | Default | Variable |
| --- | --- | --- |
| `urls` | empty (off) | `DATABASE_REPLICA_URLS`, comma-separated (a URL with commas: `APP_DATASOURCE_REPLICA_URLS_0`, `_1`, ...) |
| `username` / `password` | the primary's | `DATABASE_REPLICA_USERNAME` / `DATABASE_REPLICA_PASSWORD` (Secret) |
| `pool.maximum-size` | 20 per replica and pod | `DATABASE_REPLICA_POOL_MAX_SIZE` |
| `pool.connection-timeout` | 1s, then the read runs on the primary | `DATABASE_REPLICA_POOL_CONNECTION_TIMEOUT` |
| `pool.socket-timeout` | 15s (above the 10s statement timeout) | `DATABASE_REPLICA_SOCKET_TIMEOUT` |
| `sticky-window` | 5s; keep it above `max-lag` | `DATABASE_REPLICA_STICKY_WINDOW` |
| `max-lag` | 2s, the most a replica read can lag | `DATABASE_REPLICA_MAX_LAG` |
| `lag-check-interval` | 500ms per replica; keep it below `max-lag / 2` | `DATABASE_REPLICA_LAG_CHECK_INTERVAL` |
| `lag-check-timeout` | 1s | `DATABASE_REPLICA_LAG_CHECK_TIMEOUT` |

Pools: the primary keeps `onlineorder-db` (`DATABASE_POOL_MAX_SIZE`) and its alerts; each replica gets
`onlineorder-db-replica-N` with the primary's Hikari settings (statement, lock and idle-in-transaction timeouts, TCP
keepalives; section 4, "Environment") plus read-only connections
and an `application_name` naming the pool (visible in `pg_stat_activity`). Budget connections per database server as
section 4 does ("Connection budget"): a rolling update's `maxReplicas + 2` pods, each with its pool plus one connection
of the replica lag monitor (prod at the peak: 8 x 21 on the primary, 8 x 16 on each replica). Catalog caching:
a reader can reload an old row from a replica after an admin write, but only by starting less than `max-lag` after the
commit, so with replicas on the delayed second eviction waits `max-lag` plus `app.cache.delayed-double-delete` (3s with
the defaults; 0 still disables it). Push signals: with replicas on, each one leaves `max-lag` after its commit, so the
console read it triggers sees the change on any replica still in rotation, even when a consumer wrote it (a consumer's
write starts no sticky window; section 13).

### Failure modes

| Replica state | What happens | Seen as |
| --- | --- | --- |
| Lagging beyond `max-lag` (long query, I/O, replay paused) | Its reads go to the primary from the moment its data is `max-lag` old until a check finds it caught up | lag > 2s, routable 0, `reason="no_replica"` reads |
| Stopped, refusing connections | Out of rotation at its next check (at the latest `max-lag` after its last good one); its pool is evicted then, and again before it takes reads after the outage | lag NaN, routable 0, `UNREACHABLE` in the logs |
| Hung (accepts, never answers) | Out of rotation when its check times out (within `lag-check-interval` plus `lag-check-timeout`), at the latest `max-lag` after its last good check; a read already running on it fails after `socket-timeout`. Other replicas' checks are not delayed | as above |
| Pool exhausted | That read waits `pool.connection-timeout`, then runs on the primary; the replica stays in rotation | `reason="replica_failed"` reads |
| Promoted, or not a standby | Never gets reads (`NOT_STANDBY`): its data diverges from the primary's | routable 0 |
| Primary unreachable | No lag can be measured, every replica leaves rotation (`PRIMARY_UNKNOWN`); reads fail with the primary, as without replicas | routable 0 |
| Query cancelled by recovery | A long replica read can be cancelled when it conflicts with replayed WAL (SQL state 40001, a `CannotAcquireLockException`); `hot_standby_feedback=on` (the compose replica sets it) avoids most | `503 SERVICE_UNAVAILABLE` with `Retry-After: 1` on that read, and the WARN "Database busy, answered 503" (section 1) |

A read that is in the middle of its transaction on a replica when the replica dies fails like any query on a failing
database; there is no transparent retry. New reads fall back to the primary.

### Metrics and alerts

`onlineorder_db_routing_reads_total{target, reason}` (read-only transactions per pool: `replica-N` with reason
`replica`, or `primary` with `sticky` (read-your-writes window, or the session could not be read), `no_replica` (none
routable, or the request's replica dropped out) and `replica_failed`), `onlineorder_db_replica_lag_seconds{replica}`
(how old the replica's data may be now: an upper bound of its lag, which for a caught-up replica is the time since
its last check, up to about 0.5s), `onlineorder_db_replica_routable{replica}` and
`hikaricp_connections_*{pool="onlineorder-db-replica-N"}`. Alerts:
`OnlineOrderDbReplicaLagging` (lag > 2s for 5m; keep it equal to `max-lag`) and `OnlineOrderDbReplicaUnavailable`
(no reads for 5m: lagging, unreachable or not a standby), with promtool tests in `alerts.test.yml`.

### Running a replica

Locally, `backend/docker-compose.yml` has an optional hot standby behind a profile:

```sh
cd backend
docker compose --profile replica up -d
DATABASE_REPLICA_URLS=jdbc:postgresql://localhost:5434/onlineorder \
  FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo ./gradlew bootRun
```

`db` runs with `postgres/pg_hba.conf` (the image's own rules plus password-authenticated replication) and
`db-replica` clones it with `pg_basebackup -R` on an empty volume (`postgres/replica-entrypoint.sh`), then streams. No
replication slot is created, so a replica left stopped for long while the primary writes may fall too far behind to
resume: delete the volume `backend_onlineorder-pg16-replica-local` and start it again. Managed PostgreSQL offers read replicas
of its own; point `DATABASE_REPLICA_URLS` at their endpoints, one URL per physical replica. Do not use a
load-balanced reader endpoint: the monitor's single connection measures whichever server it landed on, while the pool's
connections spread over all of them, so a lagging server behind it would keep serving reads with no lag guard and
`max-lag` would not hold. On Kubernetes the overlays set
`DATABASE_REPLICA_URLS` in the ConfigMap; a separate replica login goes in the Secret.

Tests: `ReadReplicaRoutingIntegrationTests` (a real primary and streaming replica on the official image, built by
`PostgresReplicationContainers` from the same two files) proves which transactions read the replica, read-your-writes,
the lagging, stopped and hung cases, that a replica whose replay stops right after a write gets no read once the
write is `max-lag` old, next to a hung second replica, and that the merchant's read on a push signal sees a consumer's
write that the paused replica lacks; `ReadReplicaSessionStoreOutageTests` keeps catalog reads without a
session cookie on the replica with Redis hung, and answers a signed-in one from the primary after its one failed
session lookup; `FulfilmentReplicaRoutingContainerTests` runs the whole order flow with routing on;
`ReplicaTargetTests` (the deadline on a virtual clock, with check rounds up to 5s), `ReplicaRouterTests`,
`ReplicaLagMonitorTests`, `WalPositionHistoryTests`, `ReadYourWritesTrackerTests` and
`ReadWriteRoutingConfigurationTests` cover the parts.

## 12. After-sales refunds (V12-V12_4)

Refund requests on completed orders and the automatic refund of cancelled paid orders. Cases, refunds, the poller and
the customer and admin API are in `backend/src/main/java/io/github/luc1ferxx/foodbank/aftersales/`, the merchant's side in
`fulfilment.merchant`, the customer notifications in `fulfilment.notification`. The states, deadlines and amount rules
are in [docs/adr/0002-after-sales-state-machine.md](adr/0002-after-sales-state-machine.md), and what was built in
[docs/adr/0002-after-sales-implementation.md](adr/0002-after-sales-implementation.md); this section is the operator's
side.

### How a refund is paid

- A case reaches `REFUNDING` with an approved amount when the merchant approves, a counter-offer is accepted or times
  out, the merchant or the platform does not answer in time, or an admin arbitrates. A paid order cancelled from `PAID`
  or `ACCEPTED` opens an `ORDER_CANCELLED` case straight in `REFUNDING`, in the cancel's own transaction. It approves
  the whole total, or only 50% of it (`picked-up-cancel-refund-percent`) when the customer cancels after the pickup. The
  step that enters `REFUNDING` inserts the case's `refunds` row: `PENDING`, due at once, with `gateway_key`
  `after-sales-case:{caseId}`.
- The after-sales poller (`AfterSalesPoller`, thread `after-sales-poller`, not the shared scheduler) runs on every
  instance; its claims use `FOR UPDATE SKIP LOCKED`, so two instances never take the same case or refund. Each tick
  fires the due deadlines, then executes the due refunds one at a time:
  1. Lock and validate the refund, approved case and captured payment, then lease the row. A submission increments
     `attempts`. A lookup increments `reconciliation_attempts`. Each uses one batch slot.
  2. Call the gateway outside the business transaction. Submission and lookup share the bounded thread pool
     and timeout. The simulated gateway stores a credit under the stable key in an independent transaction.
  3. Record a matching result and the case transition together. A lost reply, expired lease or manual retry
     schedules a lookup before another submission. Only a confirmed absence with submission budget remaining
     allows a new submission under the same key. A mismatched receipt or exhausted budget requires review.
     Inspect the order, payment reference, refund key, amount and currency before retrying a failed refund.

V19 adds the reconciliation column and seeds `simulated_refund_ledger` from successful refunds. Stop older
refund workers before migration and keep them off after the switch. The ledger shares the database. A real
provider would need a key unique across environments and an authoritative lookup contract.
See [refund execution](after-sales.md#refund-execution) for failure modes and a lost-response exercise.

The settings with their variables and defaults, what startup refuses and the demo profile are under
[after-sales configuration](after-sales.md#after-sales-configuration-and-metrics). The tick budget bounds what a slow
or hung gateway costs the deadlines: each job stops claiming once the budget is spent, after one case or refund at
least, and a call already started runs to its timeout, so the next tick's deadlines wait about the budget plus one
gateway timeout (15s with the defaults).

### Metrics and alerts

| Metric (Prometheus name) | Meaning |
| --- | --- |
| `onlineorder_aftersales_refund_lookups_total{outcome}` | Lookup subset of refund outcomes. A successful lookup recovered an unconfirmed refund |
| `onlineorder_aftersales_refunds_total{outcome}` | Refunds the executor handled, counted after their transaction committed: `succeeded`, `retried` (waits for its backoff), `failed` (given up), `superseded` (another instance reclaimed it after the lease ended; this result was discarded), `unrecorded` (the result could not be recorded, or the wait was interrupted at shutdown; reclaimed after the lease), `skipped` (claimed but not due after all; ends the run), `backed_off` (the claim transaction failed) |
| `onlineorder_aftersales_cancellations_undercaptured_total` | Paid orders cancelled with a refund (the total, or a share after the pickup) above their captured payment |
| `onlineorder_aftersales_refund_gateway_threads_busy`, `..._threads_max` | Refund gateway threads running or reserved for a call (calls that outlived their timeout included), and `refund-gateway.max-threads` |
| `onlineorder_aftersales_refund_gateway_saturated_total` | Executor runs that claimed nothing because every gateway thread was held; registered at 0 on startup |
| `onlineorder_aftersales_refund_gateway_circuit_open`, `..._circuit_openings_total`, `..._circuit_blocked_total` | The instance's refund circuit: 1 while it is open, how often it opened (a failed probe counts again), and executor runs that stopped because it was open; registered at 0 on startup, also while the circuit is switched off |
| `onlineorder_aftersales_deadlines_total{trigger,outcome}` | Deadlines the poller handled: `trigger` `merchant_timeout`, `offer_timeout`, `customer_timeout`, `arbitration_timeout` (`none` for a failure on a case whose status has none); `outcome` `fired`, `skipped` (refused because the clock went back, nothing written) or `failed` (rolled back, backs off) |
| `onlineorder_aftersales_steps_total{action,from,to}` | Committed steps of cases: `action` `open`, `order_cancelled` or the trigger (`merchant_approve`, `customer_withdraw`, `admin_approve_partial`, `refund_succeeded`, ...), `from` `none` for an opening, statuses in lower case |
| `onlineorder_aftersales_merchant_decisions_total{decision}` | Merchant answers that changed a case: `approved`, `rejected`, `offered` |
| `onlineorder_deadlines_oldest_overdue_age_seconds` | How long the oldest due refund, after-sales deadline or order deadline has waited for its poller, 0 when none is past due. `OverdueWorkMonitor` reads it from the primary every 30 s on every instance, whether or not the pollers and Kafka are on, so take the maximum, never the sum. NaN before the first read and after a failed one |

Except for the gateway's, these counters are registered by their first increment, so they start at 1;
`OnlineOrderRefundsGivenUp` and `OnlineOrderCancellationsUndercaptured` therefore also fire on a series that appeared
within their 15-minute window, as `OnlineOrderDeadLettersGrowing` does. `OnlineOrderRefundsBackingOff` and
`OnlineOrderAfterSalesDeadlinesFailing` need back-offs (failed claims, failed deadlines) in every 5-minute window for
15 minutes, so a database blip does not raise them. The alerts mark when something happened; a `FAILED` refund stays
`FAILED` after the alert resolved. `OnlineOrderDeadlinesOverdue` reads how long due work has waited instead, so it also
fires for a poller that does nothing, and it lasts until the work is done. Tests are in `alerts.test.yml`.

### Runbook

**A refund was given up** (`OnlineOrderRefundsGivenUp`). List the refunds (the admin console's After-sales section shows
the same table with a retry button):

```sh
curl -sS -f "$BASE_URL/admin/refunds?status=FAILED&limit=100" -b "$ADMIN_COOKIE"
```

`status` is `PENDING`, `PROCESSING`, `SUCCEEDED` or `FAILED` in any letter case (`FAILED` when left out, 400 for an
unknown status), `limit` 1-100 (50), newest first. Each entry has `case_id`, `order_id`, `order_no`, `attempts` and
`last_error`. Attempts count submissions only. The ERROR log line "Refund ... gave up after N attempt(s): ..." has the same error. With read replicas
the list may be up to `max-lag` behind (section 11).

| `last_error` | Cause | What to do |
| --- | --- | --- |
| Gateway rejection | Permanent failure or the last confirmed rejection | Resolve the cause and retry the same key |
| Unknown outcome after repeated lookups | An earlier call may have credited the customer | Compare the ledger and payment before any manual action. Retry starts with a lookup. |
| Receipt mismatch | The returned reference, order, payment, amount or currency disagrees | Stop automatic submission and reconcile the records manually |
| "Case ... is ..., not REFUNDING", "The refund of ... is not the approved amount ...", "Order ... has no captured payment", "The refund names the payment ... but order ... was paid by ...", "The refund of ... exceeds the ... captured by payment ..." | the refund does not match its case or the order's payment; checked before every call, so nothing was paid | a retry fails the same way: correct the data, or refund the customer by hand, but do neither for a payment marked `(refunded before the restore)` (section 19) |
| "10 claims failed in a row; the last one: The claim of attempt N failed: ..." | its claim transaction failed `max-claim-failures` times in a row before any call, so nothing was paid (see "Refunds that keep backing off" below) | fix that cause, then retry |

Then retry it:

```sh
curl -sS -f -X POST "$BASE_URL/admin/refunds/<id>/retry" -b "$ADMIN_COOKIE"
```

The refund becomes `PENDING`, due at once, with its attempts reset, and the next tick looks up the same
`gateway_key` before any submission; `last_error` stays until that attempt. The audit log has `refund.retry` with `case_id`, `order_id`,
`previous_attempts` and `last_error`. A refund that is already `PENDING` answers 200 unchanged and is not audited again;
`PROCESSING` or `SUCCEEDED` answers 409 `REFUND_STATUS_CONFLICT`, an unknown id 404. The retry takes no
`Idempotency-Key`.

**Many refunds given up at once** (a gateway outage longer than the refunds keep trying: with the defaults about 21
minutes when the gateway refuses every submission, 30 to 32 when neither submissions nor lookups get an answer, and up
to about 52 when only submissions fail). Fix the gateway first. The retries share the admin's `refund-retry` bucket in
`RateLimitingFilter`: 10 tokens per login, one more every 6 s, the console's retry button included. A loop over more
than 10 refunds therefore paces itself at one retry every 6 s after the first 10 (100 refunds take about 9 minutes) or
retries a `429 RATE_LIMITED`, which retried nothing. The loop below does the latter: `--retry 5 --retry-delay 6` waits
one refill and sends the request again on a 429 (also on a 408, 500, 502, 503 or 504, which is safe: a refund already
`PENDING` answers unchanged), and `-sS -f` prints every other failure, such as a 409 for a refund another admin retried
meanwhile, and goes on with the next one. curl also prints each 429 it retries; only the refunds the loop names were
not retried.

```sh
curl -sS -f "$BASE_URL/admin/refunds?status=FAILED&limit=100" -b "$ADMIN_COOKIE" | jq -r '.[].id' > failed-refunds.txt
while read -r id; do
  curl -sS -f --retry 5 --retry-delay 6 -o /dev/null -X POST "$BASE_URL/admin/refunds/$id/retry" -b "$ADMIN_COOKIE" \
    || echo "refund $id was not retried" >&2
done < failed-refunds.txt
curl -sS -f "$BASE_URL/admin/refunds?status=FAILED&limit=100" -b "$ADMIN_COOKIE" | jq length
```

The last command lists `status=FAILED` again and should print 0. With more than 100 given up, run the loop again for
the next ones (the retried refunds have left `FAILED`). A refund that is listed again failed once more: read its
`last_error` rather than retrying it again. A mismatch from the table above fails at its next claim, within seconds; a
gateway that still fails gives the refunds up again after the times above, so list `FAILED` once more after the longest
of them, or when `OnlineOrderRefundsGivenUp` fires again.

**Refunds that keep backing off** (`OnlineOrderRefundsBackingOff`, `outcome="backed_off"`). The claim transaction failed
after it had claimed the refund, before any call: a database error (lock or statement timeout, a lost connection) or an
exception while the refund was checked against its case and payment. Only that refund backs off, in a transaction of
its own and only while it is still at the version claimed: its next attempt, or for an expired lease the lease's end,
moves `retry-backoff` (10s) ahead and `last_error` becomes "The claim of attempt N failed: ...". The refunds behind it
are still executed. It uses up no attempt, but it counts in `claim_failures` (V12_3): once
`app.after-sales.refund.max-claim-failures` (10, about 100 s of failures at the default backoff) of its claims failed in
a row, the last one gives it up (`FAILED`, attempts unchanged, `last_error` "10 claims failed in a row; the last one:
The claim of attempt N failed: ...", `OnlineOrderRefundsGivenUp` follows) for an admin to retry once the cause is fixed;
any other step of the refund, an admin retry included, starts the count over. Until then an admin retry of a `PENDING`
refund changes nothing. Find it in `GET /admin/refunds?status=PENDING` (or `PROCESSING`) by its `last_error`, or:

```sql
SELECT id, case_id, order_id, status, attempts, claim_failures, next_attempt_at, claimed_until, last_error
FROM refunds
WHERE status IN ('PENDING', 'PROCESSING') AND last_error LIKE 'The claim of attempt %'
ORDER BY updated_at;
```

The WARN log "The claim of refund <id> of case <case> (order <order>) failed before attempt N; retrying at ..." carries
the exception. Fix the cause; the next claim then proceeds as usual. A failure of the claim query itself (database
unreachable) is not counted: the run ends, and the poller logs "After-sales refund poll failed; retrying every ..."
with the stack trace once, then "After-sales refund poll failed N times in a row: ..." per failed tick, and "After-sales
refund poll resumed after N failed poll(s)" once it works again.

**Repeated gateway failures.** Set `AFTER_SALES_REFUND_GATEWAY_FAILURE_THRESHOLD` to a positive number of
consecutive unknown or retryable results to open the circuit. The default is zero (disabled). Each instance
shares one circuit between refund submissions and provider lookups. An open circuit skips new claims without
spending attempts. Calls already in progress can finish. After `AFTER_SALES_REFUND_GATEWAY_OPEN_DURATION`
(default `30s`) the next eligible refund probes the gateway. A definite answer, including a permanent
business rejection or a lookup that found no record, closes the circuit. Another uncertain or retryable
result restarts the cooldown. A delayed answer from before the trip cannot close the new circuit.

Monitor `onlineorder_aftersales_refund_gateway_circuit_open`, `..._openings_total` and `..._blocked_total`.
Blocked polls count scheduler ticks, not refunds. The gauge can stay open with an empty queue until a probe
has work. The warning tests for repeated openings instead. Inspect overdue refunds and provider errors before
changing either setting. To revert, set the threshold to zero and restart. Outstanding work still uses the
same gateway key and reconciliation path. Run the [isolated exercise](../load-tests/resilience/README.md)
with `--only circuit` to check pausing, concurrent order placement and recovery against the simulated ledger.

**A hung gateway.** A call that does not answer within `refund-gateway.timeout` leaves the outcome unknown and
schedules reconciliation. The call is interrupted. A call ignoring the interrupt keeps its thread. Once all `max-threads` threads are held that way, no
refund is claimed, so none uses up an attempt, until one of them returns: WARN "All 4 refund gateway threads are held
by calls that did not return within their timeout; ...", then INFO "A refund gateway thread is free again; ...".
Meanwhile `onlineorder_aftersales_refund_gateway_threads_busy` equals `onlineorder_aftersales_refund_gateway_threads_max`,
`onlineorder_aftersales_refund_gateway_saturated_total` grows by one per poller run (about one a second), and after 10
minutes `OnlineOrderRefundGatewaySaturated` fires. `PENDING` refunds whose `next_attempt_at` has passed pile up while
`onlineorder_aftersales_refunds_total` stands still. Check the payment gateway; a restart frees the threads, and the
refunds whose calls were cut off are reclaimed once their leases end, with the same gateway key.

**An undercaptured cancellation** (`OnlineOrderCancellationsUndercaptured`). A paid order was cancelled with a total
above what its `order_payments` row captured. Checkout records the order's total as captured, so this points at a row
changed outside the application. If the payment is marked `(refunded before the restore)`, step 6 of section 19 changed
it, and its customer has the money: nothing is left to do. The `ORDER_CANCELLED` case is opened anyway, and the WARN
"Order <id> was cancelled with a refund of ... but its payment ... captured only ...; the refund of case <case> will be
given up ..." names the order, the payment and the case. The refund becomes `FAILED` at its first claim with "The refund
of ... exceeds the ... captured by payment ..." (`OnlineOrderRefundsGivenUp` fires too), and a retry fails the same
check. Refund the customer by hand, outside the application; the case stays `REFUNDING` and its refund `FAILED`, since
no endpoint closes either.

**Paid orders without a payment record.** Checkout writes `order_payments` (`CAPTURED`, provider reference `SIMPAY-...`)
in the transaction that creates a `PAID` order. Orders paid before V12 have no row, nor do orders checked out as
`PLACED` and moved to `PAID` by an admin, nor orders that a pod of the previous release took during the rollout or
after a rollback. Such an order gets no automatic refund when it is cancelled (WARN "Order <id> was cancelled after
payment without a captured payment; no automatic refund"; no case, no metric), and it cannot be submitted for
after-sales: it is left out of `eligible_orders`, and `POST /orders/{orderId}/after-sales` answers 409
`AFTER_SALES_NOT_ELIGIBLE` "Order has no captured payment". Refund those customers by hand. The paid orders cancelled
without a refund since the release:

```sql
SELECT o.id, o.order_no, o.total_price, o.currency, h.occurred_at AS cancelled_at
FROM orders o
JOIN order_status_history h ON h.order_id = o.id
WHERE o.status = 'CANCELLED' AND o.total_price > 0
  AND h.to_status = 'CANCELLED' AND h.from_status IN ('PAID', 'ACCEPTED')
  AND h.occurred_at >= '<V12 rollout, UTC>'
  AND NOT EXISTS (SELECT 1 FROM order_payments p WHERE p.order_id = o.id);
```

**Deadlines.** A deadline whose step rolled back (`onlineorder_aftersales_deadlines_total{outcome="failed"}`, WARN
"After-sales deadline <trigger> of case <id> (order <order>) failed (attempt N); retrying at ...") is tried again after
`poller.retry-backoff` (30s), with no limit on the tries. Its `deadline_at` does not move, so the customer's and the
merchant's answers stay refused meanwhile. `OnlineOrderAfterSalesDeadlinesFailing` fires once deadlines have kept
failing for 15 minutes; a poller that is off or stopped counts nothing there, and `OnlineOrderDeadlinesOverdue` (below)
fires instead. A case whose deadline passed minutes ago means the poller is off, stopped or keeps failing (the
application writes UTC, section 3):

```sql
SELECT id, order_id, status, deadline_at, deadline_retry_at, deadline_attempts
FROM after_sales_cases
WHERE deadline_at < (now() AT TIME ZONE 'UTC') - INTERVAL '5 minutes'
ORDER BY deadline_at;
```

**Order deadlines** (`OnlineOrderOrderDeadlinesFailing`). The fulfilment deadline poller cancels a `PAID` order no
merchant accepted in time (`ACCEPT`, `MERCHANT_TIMEOUT`) and a `PLACED` order nobody paid (`PAYMENT`,
`PAYMENT_TIMEOUT`; docs/fulfilment.md). A deadline whose cancel rolled back (WARN "Order deadline <type> for order <id>
failed (attempt N); retrying in ..." with the exception) is tried again after `deadline-poller.retry-backoff` (30s),
with no limit on the tries, and `onlineorder_fulfilment_timeouts_total{result="failed"}` counts every try. A lock
timeout clears on its own; failures that last 15 minutes point at the cancel path itself: the cancellation refund of a
paid order (above), the stock it gives back (section 14) or its `order.cancelled` event (one that breaks its schema
raises `OnlineOrderEventSchemaViolations` as well). Meanwhile an `ACCEPT` deadline's order stays `PAID`, neither
cancelled nor refunded, and its merchant can still accept it; a `PAYMENT` deadline's order stays `PLACED` and keeps its
stock. A customer's cancel, a merchant's reject and an admin's cancel of such an order take the same path, so they fail
too when that path is the cause. Each try moves `due_at` on, so the failing deadlines are found by their attempts:

```sql
SELECT order_id, deadline_type, due_at, attempts, last_error
FROM order_deadlines
WHERE attempts > 0
ORDER BY attempts DESC;
```

Fix the cause; the next try fires the deadline, or drops it if the order has moved on meanwhile. A poller that is off
or stopped counts nothing here, and `OnlineOrderDeadlinesOverdue` (next) fires instead.

**Overdue refunds or deadlines** (`OnlineOrderDeadlinesOverdue`). The oldest due refund, after-sales deadline or order
deadline has waited over 15 minutes. The pollers look every second and any instance's poller can take the work, so a
healthy age is 0 or a few seconds. Meanwhile refunds are not paid, after-sales cases stay in their status past the
deadline, or orders nobody accepted or paid are not cancelled. First see which of the four is overdue (UTC, oldest
first):

```sql
SELECT 'refund' AS waiting, MIN(next_attempt_at) AS due FROM refunds WHERE status = 'PENDING'
UNION ALL SELECT 'refund lease', MIN(claimed_until) FROM refunds WHERE status = 'PROCESSING'
UNION ALL SELECT 'after-sales deadline', MIN(deadline_at) FROM after_sales_cases
UNION ALL SELECT 'order deadline', MIN(due_at) FROM order_deadlines
ORDER BY due;
```

The first three wait for the after-sales poller (thread `after-sales-poller`), the last one for the fulfilment deadline
poller (thread `fulfilment-deadline-poller`). For that poller, check in this order:

- The switch: `AFTER_SALES_POLLER_ENABLED` or `FULFILMENT_DEADLINE_POLLER_ENABLED`. Unset, it follows `KAFKA_ENABLED`;
  set, only `true` turns the poller on (`on`, `yes` and `1` leave it off). A poller logs nothing when it starts, so read
  the setting of the running instances, not their log.
- The thread's last log line. A failing poll logs "After-sales deadline poll failed; ...", "After-sales refund poll
  failed; ..." or "Order deadline poll failed; ..." with the exception once, then "... failed N times in a row: ..."
  every tick, and "... resumed after N failed poll(s)" when it works again. When there is no such line, take a thread
  dump (section 3): the thread is missing when the poller is off, and its stack shows where it hangs when it is stuck.
- A single row. An after-sales deadline that keeps failing keeps its `deadline_at`, so one such case is enough
  ("Deadlines" above; `OnlineOrderAfterSalesDeadlinesFailing` fires too). A refund whose claim fails and an order
  deadline that fails get a new time with every try and have alerts of their own.
- The payment gateway. Refunds stay due while hung calls hold every gateway thread ("A hung gateway") or the circuit is
  open ("Repeated gateway failures"). They also fall behind while every call times out, which no other alert shows: a
  poller runs one refund at a time, so an instance gets through only five or six a minute (WARN "Refund ... needs
  reconciliation after submission ..." for each).

Once the poller works again it takes the backlog by itself, the oldest first.

**Arbitration queue.** `GET /admin/after-sales` lists `IN_ARBITRATION` cases by default (another status with
`?status=`, any letter case; 400 for an unknown status), the nearest deadline first. A case nobody arbitrates within
`arbitration-timeout` (72h) is refunded the amount requested. `POST /admin/after-sales/{caseId}/arbitrate` takes an
`Idempotency-Key` and is audited as `after_sales_case.arbitrate`.

**Events.** After-sales events go through the outbox to `after-sales-events` (aggregate type `AFTER_SALES_CASE`), so a
`FAILED` after-sales event holds back its case's later events like any other (`OnlineOrderOutboxAggregatesBlocked`,
section 8): that case's merchant inbox row and notifications stop moving, while the case itself still moves in the
database. The two consumer groups use `orderEventKafkaListenerContainerFactory`; a record they cannot handle goes to the
order DLT and is replayed with `POST /dead-letters/{id}/replay`. The merchant inbox only moves forward by the case's
version; a replayed older event counts in
`onlineorder_events_stale_skipped_total{consumer="merchant-aftersales-consumer"}`. Merchant commands need the inbox
row: until `onlineorder-merchant-aftersales` has consumed the case's `aftersales.case_opened`, the merchant's commands
on it answer 404 (`OnlineOrderKafkaConsumerLag` covers the group), while the merchant's deadline runs from the opening.
So a case whose `aftersales.case_opened` stays undelivered for longer than `merchant-response-timeout` (24h), because
Kafka is down, the event is `FAILED` or dead-lettered, or the group is stopped, ends in `MERCHANT_TIMEOUT` with the
refund the customer asked for, which the merchant never saw ([ADR 0002](adr/0002-after-sales-state-machine.md)
section 16, risk 8). `OnlineOrderOutboxBacklogStale`, `OnlineOrderOutboxEventsFailed` and
`OnlineOrderDeadLettersGrowing` warn of the first three causes: keep the timeout far above the time it takes to act on
them. A stopped group raises no alert: the lag alert (over 1,000 records behind for 10 minutes) reads the lag the
consumers report, and a consumer that is not running reports none.

**Rate limits.** Every after-sales `POST` has a per-login bucket in `RateLimitingFilter`: `customer-after-sales` (the
customer's five commands, 20 and one every 3 s), `merchant-after-sales` (approve, reject, offer; 30 and one every 2 s),
`after-sales-arbitrate` and `refund-retry` (10 and one every 6 s each). Refusals count in
`onlineorder_security_rate_limit_rejected_total{route="..."}`. Replays of an `Idempotency-Key` take a token like any
request; a refused one never reached the handler and can be retried with its key.

Not covered yet: the after-sales tables (cases, lines, history, refunds, payments) have no retention or partitioning; a
customer is not notified when a refund is given up.

### Rollout (V12-V12_4)

**V12** creates `order_payments`, `after_sales_cases`, `after_sales_case_lines`, `after_sales_case_history`, `refunds`
and `merchant_after_sales_cases`, all empty, and changes one existing table: `order_notifications` gets
`dedup_scope TEXT NOT NULL DEFAULT ''` (catalog only) and its unique key `uq_notification_order_event (order_id,
event_type)` is replaced by `uq_notification_order_event_scope (order_id, event_type, dedup_scope)`. Adding that
constraint builds a unique index over the whole table under the `ACCESS EXCLUSIVE` lock the `ADD COLUMN` took: reads and
writes of `order_notifications` wait. The foreign keys of the new tables take `SHARE ROW EXCLUSIVE` on `orders` and
`order_history_items` at the start of V12, and Flyway holds every lock until V12 commits, so inserts and updates of
orders (checkouts, every status change) wait for the index build as well. On a large `order_notifications` (several rows
per order) V12 is therefore not online-safe. Measured on PostgreSQL 15 in Docker on a laptop, table in cache: 2 million
rows in 0.4 s; a colder or larger table takes longer. V12 cannot be prepared ahead like V7: it adds the column and the
constraint without `IF NOT EXISTS` and always builds its own index.

**V12_1** adds the currency checks of the six new tables (empty, nothing scanned). **V12_2** adds the nullable
`idempotency_requests.case_id` (catalog only) and its foreign key `fk_idempotency_after_sales_case` to
`after_sales_cases (id) ON DELETE CASCADE`. The key is validated at once (it is not added `NOT VALID`): one scan of
`idempotency_requests`, which finds every `case_id` NULL and so looks nothing up, under the `ACCESS EXCLUSIVE` lock of
the column change until V12_2 commits. Checkouts and every idempotent command write that table and wait. It only keeps
`CLEANUP_IDEMPOTENCY_RETENTION` (3d) of requests; 500,000 rows took 26 ms in the same setup. **V12_3** adds
`refunds.claim_failures INTEGER DEFAULT 0 NOT NULL` (catalog only: a constant default) and its check
`chk_refund_claim_failures`, validated by one scan of `refunds` under the `ACCESS EXCLUSIVE` lock of the column change;
only the refund executor and the admin refund endpoints wait, and `refunds` holds one row per refunded case. **V12_4**
adds `orders.picked_up_at TIMESTAMP` (nullable, no default: catalog only, a brief `ACCESS EXCLUSIVE` lock on `orders`
and no rewrite). A pickup fills it in the delivery transaction (docs/fulfilment.md "Pickup and cancellation"); the
order-delivery consumer fills it from `delivery.picked_up` only for a pickup an older pod recorded. Deliveries picked
up before the release have none, so a customer who cancels one of those still gets the whole order back. An older pod
neither writes nor reads the column.

How to run it: time V12 against a restored copy of production first (`SELECT COUNT(*),
pg_size_pretty(pg_total_relation_size('order_notifications')) FROM order_notifications`), then follow steps 1-4 of
"Deploying the release with V7-V7_2" (section 7): `SPRING_FLYWAY_INITSQLS` with a `lock_timeout`, scale to zero, one
replica that migrates alone, then the autoscaler's `minReplicas`. Then no application traffic waits on these locks, and
only the migrations' duration matters: it must fit the `startupProbe` allowance (about three minutes); raise its
`failureThreshold` for this release, or plan a maintenance window, when it does not. Create `after-sales-events`
beforehand where the application may not create topics (it uses `KAFKA_ORDER_TOPIC_PARTITIONS` partitions and
`KAFKA_ORDER_TOPIC_REPLICAS` replicas); until it exists, after-sales events fail to publish (section 8).

No pod of the previous release may run next to this one:

- The previous release inserts notifications with `ON CONFLICT (order_id, event_type)`. Once V12 has dropped that key,
  PostgreSQL rejects the statement ("there is no unique or exclusion constraint matching the ON CONFLICT
  specification"), so the old pods' consumers fail, and dead-letter, every event they write a notification for: every
  order event, and `delivery.assigned`, `delivery.picked_up` and `delivery.delivered`. Replay those dead letters once
  only pods of this release run.
- The previous release writes no `order_payments` row at checkout and opens no refund when it cancels a paid order: the
  orders it takes or cancels get no automatic refund (see "Paid orders without a payment record").

A rollback after V12 has the same two effects for as long as the previous release runs: every event that writes an
order or delivery notification is dead-lettered (replay them after rolling forward), and paid orders it cancels get no
refund case. Open cases stop meanwhile, since only this release fires their deadlines and executes their refunds; they
continue once it is back. Giving the previous release its key back (`UNIQUE (order_id, event_type)`) only works while
no order has two notifications of the same event type, which an order's second after-sales request produces. Prefer
rolling forward.

## 13. Push signals (SSE)

`GET /events/stream` ([ADR 0003](adr/0003-push-signals.md), docs/push-signals.md "Push Signals (SSE)") keeps one text/event-stream
response open per signed-in browser tab. After a commit that changes a merchant's orders or after-sales cases, a
rider's deliveries or a customer's notifications, the writer publishes a signal without data (with read replicas,
`DATABASE_REPLICA_MAX_LAG` after the commit, so the read it triggers sees the change on a replica too; section 11),
and the open streams of that restaurant, rider or customer tell their page to re-read its REST list. The consoles keep polling every 60
seconds while their stream is open (15 s without it). A customer's page reads its refund cases every 10 s with or
without the stream while one is open or refunding. So everything here degrades to polling, never to wrong data.

### What runs where

| Thread | Does |
| --- | --- |
| `push-keepalive` | Every `PUSH_KEEPALIVE_INTERVAL` (25s): `:keepalive` to every stream (finds the clients that went away). It reads nothing from the database, so a slow or unreachable database never delays a keepalive |
| `push-access-check` | One `PUSH_KEEPALIVE_INTERVAL` after its previous round ended: the active flag of every merchant and rider stream, read from the primary; a deactivated login gets `event: forbidden` and its stream ends, and a check that fails keeps the stream |
| `push-delay` | Only with read replicas (`DATABASE_REPLICA_URLS`): holds each committed signal for `DATABASE_REPLICA_MAX_LAG` (2s), the most a replica read can lag, then hands it to `push-publisher` (`push-delivery` with `PUSH_FANOUT=local`), so the read the signal triggers finds the change on any replica still in rotation. Handing on never waits, so its queue fills only with a burst: 10,000 signals committed on the pod within `max-lag`. Signals still waiting when the pod stops are lost |
| `push-publisher` | The Redis `PUBLISH` of each committed signal (`PUSH_FANOUT=redis`), so a writer never waits for Redis |
| `push-delivery` | Writes each signal the subscription received to this pod's streams of its recipient |
| `push-subscriber` | Starts the subscription in the background and retries it (1s, doubling to 30s) while Redis is unreachable at startup; afterwards Lettuce reconnects and subscribes again by itself. Once the subscription started, every `PUSH_PROBE_INTERVAL` (30s) it publishes a probe on the `:probe` channel and checks that the previous one came back, which feeds `onlineorder_push_subscribed` |

None of them is a `TaskScheduler` bean: a second one would make Spring Boot back off the scheduler every `@Scheduled`
job runs on. Their queues hold 10,000 signals each; a full queue drops the signal and counts it as a publish failure.

### Redis channel

Every pod publishes on and subscribes to `onlineorder:push:v1` (`PUSH_CHANNEL`), messages like
`{"recipient":"restaurant:5","topic":"merchant.orders"}` (recipients `customer:{id}`, `restaurant:{id}`, `rider:{id}`;
topics `notifications`, `merchant.orders`, `merchant.after_sales`, `rider.deliveries`). Pub/sub keeps nothing: a pod
that is not subscribed when a message is published never sees it. To know that it still receives, every pod also
subscribes to the sibling channel `onlineorder:push:v1:probe` (the signal channel plus `:probe`) and publishes there,
every `PUSH_PROBE_INTERVAL` (30s), a probe `{"probe":"<instance id>","seq":N}` (the instance id is a random UUID
made at startup, the sequence a counter); every pod receives every other pod's probes and ignores them, and only its
own coming back before the next one keeps `onlineorder_push_subscribed` at 1. Check it with:

```sh
redis-cli PUBSUB NUMSUB onlineorder:push:v1    # one subscriber per running pod
redis-cli SUBSCRIBE onlineorder:push:v1        # watch the signals go by
redis-cli SUBSCRIBE onlineorder:push:v1:probe  # a probe per pod every 30 s
```

Unknown message properties are ignored, so a release may add some. Any other change of the message format takes a new
channel suffix (`:v2`), like the session namespace: pods of the old and the new release then do not see each other's
signals during the rollout, which only costs the fallback polls. `PUSH_FANOUT=local` delivers in-process only (the
`h2` profile, tests, a single instance); with several pods it would leave every stream blind to the other pods' writes.

### Metrics

| Metric | Read it as |
| --- | --- |
| `onlineorder_push_streams` | Open streams on the pod, about one per open console tab; compare with `PUSH_MAX_STREAMS` |
| `rate(onlineorder_push_signals_total[5m])` by `topic` | Committed changes that published a signal (counted on the writing pod) |
| `rate(onlineorder_push_deliveries_total[5m])` by `topic` | Signals written to a stream (counted on the pod holding it); zero while signals rise means no stream listens or the subscription is down |
| `rate(onlineorder_push_publish_failures_total[5m])` | Signals that could not be handed on: Redis unreachable or slow (`spring.data.redis.timeout`), or a full `push-delay`, `push-publisher` or `push-delivery` queue. Clients poll meanwhile |
| `onlineorder_push_subscribed` | 1 while the pod receives the channel's messages (its own probe, published every `PUSH_PROBE_INTERVAL` on the `:probe` channel, came back before the next one), 0 while it does not come back (not subscribed while publishing fine, or a stuck `push-delivery` thread, which handles the probes too) or cannot be published (Redis unreachable): either way the pod delivers nothing to its streams, and its consoles poll every 60 s. A constant 1 with `PUSH_FANOUT=local` |
| `http_server_requests_seconds_count{uri="/events/stream",status=~"429\|503"}` | Streams refused at a limit |

The dashboard row "Push signals (SSE)" plots them: open streams per instance, signals published and delivered per
topic, the publish failures with the refused streams, and the subscription stat (the share of the selected instances
whose `onlineorder_push_subscribed` is 1).

### Alerts

| Alert | Fires when | Do |
| --- | --- | --- |
| `OnlineOrderPushPublishFailures` | `onlineorder_push_publish_failures_total` rose in every 5-minute window for 10 minutes | The WARN log "Could not publish a push signal on Redis channel ...; clients fall back to polling" (one per streak) has the cause of a failed publish. Check Redis as for `OnlineOrderRateLimiterFailingOpen` (`PING`, latency, memory) and that the application's Redis user may `PUBLISH` on the channel (`ACL GETUSER <user>`). A Redis outage fires the rate-limit alert and breaks the sessions too; failures here alone are pub/sub or a queue full behind a stuck thread (its drops log at DEBUG only; a thread dump, section 3, shows the thread): `push-publisher` behind a stuck publish, or `push-delivery` behind stuck writes to the pod's streams. A stuck `push-delivery` also holds back the pod's own probes, so `OnlineOrderPushSubscriptionDown` fires for that pod first. With read replicas, a full `push-delay` queue drops signals too; that thread never waits, so its queue is full only while the pod commits 10,000 signals within `DATABASE_REPLICA_MAX_LAG` (its `onlineorder_push_signals_total`, summed over the topics, then rises by about 5,000 a second with the default 2s). The INFO log "Push signals reach Redis channel ... again" ends a streak of failed publishes; the signals lost meanwhile are not replayed, the consoles' next poll shows the changes |
| `OnlineOrderPushSubscriptionDown` | `onlineorder_push_subscribed` of an instance has been 0 for 5 minutes: its own probe has not come back (not subscribed while publishing fine, Redis unreachable, or its `push-delivery` thread stuck), so it delivers nothing to its streams | That pod is not subscribed to `onlineorder:push:v1` (Redis restarted and Lettuce has not subscribed again, a channel renamed on one side) or cannot reach Redis: `redis-cli PUBSUB NUMSUB onlineorder:push:v1` should show one subscriber per running pod, and the pod's log has the WARN "Push subscription lost on channel ..." where it started and the INFO "Push subscription restored on channel ..." once it is back. If the pod is subscribed and reaches Redis, its `push-delivery` thread may be stuck: the pod's probes are handled on that thread, behind the signals it has not yet written to its streams. A thread dump (section 3) shows where it waits, and once its queue is full the signals it drops count in `onlineorder_push_publish_failures_total`. Its streams get keepalives only meanwhile and its consoles poll every 60 s; nothing needs replaying. A pod that does not get the subscription back is restarted (a restart renews it). Pods of two releases with different `PUSH_CHANNEL` values each probe their own channel, so this does not see that split. A whole Redis outage fires `OnlineOrderPushPublishFailures` and the rate-limit alert too; this one alone is that pod's subscription, its path to Redis or its `push-delivery` thread |
| `OnlineOrderPushStreamsRefused` | an instance answered `503` to stream connects in every 5-minute window for 10 minutes | `onlineorder_push_streams` of that instance near `PUSH_MAX_STREAMS` (2000): add pods or raise the limit (below `SERVER_TOMCAT_MAX_CONNECTIONS`). Otherwise the instance's login lookups cannot reach the database (the 5xx rate and the Hikari alerts show it too), Redis reads the sessions but does not save them (WARN "Session store unavailable, answered 503: GET /events/stream"; check its memory, its disk and that it is still a master), or the instance has been shutting down for longer than its grace period. The refused browsers poll and try again after 30 s, doubling to 5 minutes; nothing needs replaying |

### Limits and capacity

A stream holds a connection, never a thread (servlet async). `PUSH_MAX_STREAMS` (2000 per pod) answers `503` above it,
or while the pod shuts down; keep it below `SERVER_TOMCAT_MAX_CONNECTIONS` (8192), which every other request shares.
`PUSH_MAX_STREAMS_PER_USER` (5) answers `429 PUSH_STREAM_LIMIT`; it counts per pod, so a login whose tabs land on
several pods may hold that many on each. A browser whose stream is refused polls at the old interval. A stream ends
after `PUSH_STREAM_TIMEOUT` (30m, its own async timeout, so `spring.mvc.async.request-timeout` does not apply) and the
browser reconnects after the `retry: 5000` it got first. On SIGTERM a pod completes its streams before Tomcat's
graceful shutdown starts, so they do not hold the shutdown and their browsers reconnect to another pod (the preStop
sleep has already taken the pod out of the endpoints).

### Proxies and the ingress

Each frame must reach the browser when it is written, and the connection must survive the 25 s between keepalives.
The response carries `Cache-Control: no-cache` and `X-Accel-Buffering: no` (nginx stops buffering it). On Kubernetes
`/events/stream` has its own Ingress, `onlineorder-events` in `deploy/k8s/base/ingress.yaml` (ingress-nginx applies
annotations per Ingress), with `proxy-buffering: "off"` and 120-second read and send timeouts; the staging overlay
patches its host and TLS secret with the main Ingress. Another proxy in front needs the same: no buffering or
compression of `text/event-stream`, and an idle timeout well above 25 s. Separately, a proxy that reuses idle
connections to the pods, as ingress-nginx does, must close an idle one before Tomcat does at 75 s
(`SERVER_TOMCAT_KEEP_ALIVE_TIMEOUT`, section 4): ingress-nginx's `upstream-keepalive-timeout` is 60 s by default. A
proxy that buffers shows as streams that open (`onlineorder_push_streams` rises) while the consoles only change on their
fallback polls.

### Checking a stream

```sh
curl -s -c /tmp/push-cookies -o /dev/null -w '%{http_code}\n' \
  --data-urlencode "username=$EMAIL" --data-urlencode "password=$PASSWORD" http://localhost:8080/login
curl -N -b /tmp/push-cookies -H 'Accept: text/event-stream' http://localhost:8080/events/stream
```

`EMAIL` and `PASSWORD` are a login of the role to check (locally, one of the demo merchants of
`db/demo/afterMigrate__seed_demo_fulfilment.sql`). The second command prints `retry: 5000` at once, `:keepalive` every 25 seconds and, for example after a paid order of
Burger King, `event: signal` with `data: {"topic":"merchant.orders"}`. `401` means the session cookie is missing,
`403` a deactivated merchant or rider, `429` or `503` a limit above. Without `-N` curl buffers the output, and nothing
appears until the stream ends.

### Failure modes

- Redis down: publishes fail (`onlineorder_push_publish_failures_total` grows, `OnlineOrderPushPublishFailures` after
  10 minutes of it, one warning per streak in the log) and the subscription waits for Lettuce to reconnect; the probe
  stops coming back, so `onlineorder_push_subscribed` drops to 0 within two probe intervals (the WARN "Push
  subscription lost on channel ...") and `OnlineOrderPushSubscriptionDown` fires after 5 minutes of it; streams stay
  open and get only keepalives, and the consoles poll every 60 s (a `503` until Redis is back, since their sessions are
  there too: section 1). When Redis is back the log says `Subscribed to push
  channel onlineorder:push:v1` and, once a probe came back, `Push subscription restored on channel ...`; signals
  published in between are lost, the next poll or signal shows the change.
- A deactivated merchant or rider: their stream gets `event: forbidden` within one keepalive interval, and their next
  connect is `403`; every merchant and rider REST request checks the flag anyway.
- A logout does not end the streams the browser had open (the client closes them; signals carry no data); the
  stream timeout bounds how long one stays open.

## 14. Menu item stock (V15)

Checkout takes the stock of limited menu items and every cancel gives it back (docs/correctness.md "Stock"); admins
read, set and remove limits through `/admin/menu-items/{menuItemId}/stock` (docs/api.md).

### Rollout (V15)

V15 adds `menu_items.stock_remaining` (nullable, no default: catalog only) and its check
`chk_menu_item_stock_remaining_non_negative`, validated by one scan of the small `menu_items` table, then
`order_history_items.stock_reserved` (a constant default: catalog only). Nothing is rewritten, but Flyway runs the
three statements in one transaction: it holds the `ACCESS EXCLUSIVE` lock on `menu_items` from the first statement
until V15 commits, through its wait for the lock on `order_history_items`, and the statements on a table queue behind
V15 from the moment it waits for that table's lock. So menu loads that miss the cache, add-to-cart and checkouts wait
from the start, and order reads and status changes (both read the order's lines) once V15 reaches
`order_history_items`. The locks are brief only while no other transaction holds either table: Flyway's connections
have no `lock_timeout`, so a long one (a report, a backup, a `psql` session) stalls all of that for as long as it
runs. Add `"SPRING_FLYWAY_INITSQLS=SET lock_timeout = '1s'"` for this release (step 1 of "Deploying the release with
V7-V7_2", section 7): a lock held longer then fails V15 after 1 s, which rolls back and is retried when the pod
restarts. Keep it below the pool's `lock_timeout` (3 s) with V15's two waits added up: V15 holds `menu_items` while it
waits for `order_history_items`, so a menu read queued behind its first wait waits through the second too, and an old
pod's request that waits 3 s fails with `55P03`. An upgrade from v0.1.x to a release with V16 runs both in one start
under the same setting, and 1 s serves V16 too (section 15). At 1 s a regular autovacuum of `menu_items` or
`order_history_items` no longer gives way: PostgreSQL cancels one that blocks a lock request only once the request
has waited `deadlock_timeout` (1 s by default), and a `lock_timeout` of 1 s ends the wait first, so V15 fails on every
start until the autovacuum ends. Just before the deploy, look for one
(`SELECT pid, query FROM pg_stat_activity WHERE backend_type = 'autovacuum worker'`; the query names the table), and
let it finish or end it with `SELECT pg_cancel_backend(<pid>)`. Keep the statement order, `menu_items` first: a
checkout of the previous release reads `menu_items` before it inserts into `order_history_items`, so altering
`order_history_items` first could deadlock with it.

Pods of the previous release may run next to it, with two effects:

- They ignore limits: their checkouts neither check nor take stock, so set limits only once the rollout is done (after
  a rollback the previous release ignores them again), and their cancels give nothing back, which can only leave the
  stock too low.
- After V15 commits, their server-side prepared statements that select every column of the two tables (a restaurant's
  menu on a cache miss, the lines of an order list) fail once per connection ("cached plan must not change result
  type"), as after V11 (section 10), and on a read replica's pool once the replica has replayed V15. Those requests
  answer `500`; a rollout with no old pod running (steps 2-4 of "Deploying the release with V7-V7_2") avoids it.

## 15. Login lookups (V16)

A login reads its account and its authorities by `LOWER(email)` (`AppConfig`) and records the attempt by it
(`CustomerRepository`); staff provisioning checks the email the same way. The `UNIQUE` constraint on `customers.email`
cannot serve that and `authorities.email` had no index, so every login scanned `customers` twice and `authorities` once.
V16 (`backend/src/main/java/db/migration/V16__Add_lower_email_indexes.java`) adds `idx_customers_lower_email` and
`idx_authorities_lower_email` on `LOWER(email)`; H2 cannot index an expression and only records the version.
`LoginEmailIndexPostgresTests` checks that those statements use them.

### Rollout (V16)

Like V3, both are plain `CREATE INDEX` statements in Flyway's transaction, and each takes a `SHARE` lock on its table.
Reads pass (the login lookups among them, and the foreign key checks of other tables' writes), but every write to
`customers`, and from the second statement on to `authorities`, queues behind V16 from the moment it asks for that
lock until it commits. Signups, staff provisioning and the update every login makes (`last_login_at`, or the failed
attempts) therefore wait for both builds, measured at 0.8 s each for a million customers on PostgreSQL 16, and give up
after the pool's `lock_timeout` (3 s), so above about two million customers logins fail until V16 commits: deploy it
in a quiet period then. Only pods of the previous release serve meanwhile (the pod that runs V16 opens its ports
after Flyway), and they answer these with their old errors, not section 1's `503`: a signup or a wrong password gets
`401` "Authentication required", staff provisioning `500`, and a right password `500` with the client signed in all
the same; none carries `Retry-After`, and the log shows `UncategorizedSQLException` (SQL state `55P03`) instead of the
"Database busy" WARN line. Those answers tell a right password from a wrong one and count no wrong one, the gap this
release closes for itself (section 1), so keep the window shut: steps 1 and 2 below keep V16's waits for its locks
short, and above about two million customers, where the builds alone outlast 3 s, take `POST /login` offline at
the ingress until V16 has committed.

The wait for the lock can outlast the builds. Flyway's connections have no `lock_timeout` (section 14), so V16 waits
without limit behind any session that holds a conflicting lock on `customers`: an uncommitted write (a `psql` session
idle in transaction), a manual `VACUUM` or `ANALYZE`, or an autovacuum that prevents wraparound, which unlike the
others does not give way. Writes fail for as long as that session holds on, past 3 minutes the startup probe restarts
the container, and the next start queues again. So:

1. Add `"SPRING_FLYWAY_INITSQLS=SET lock_timeout = '1s'"` for this release (step 1 of "Deploying the release with
   V7-V7_2", section 7). V16 holds `customers` while it waits for `authorities`, so its two waits add up (section
   14): a write queued behind the first can wait through both, and through the build between them. 1 s each keeps
   the two waits at 2 s, below the pool's 3 s; the builds come on top, so on a large table step 2 matters most, since
   it leaves V16 nothing to wait for. A lock held longer fails V16, which rolls back and is retried when the pod
   restarts, while the queued writes go through. The same 1 s serves V15 when an upgrade from v0.1.x runs both in one
   start (section 14). At 1 s a regular autovacuum of `customers` or `authorities` no longer gives way (section 14),
   and the query of step 2 lists it.
2. Just before the deploy, look for sessions V16 would queue behind. Every row is one; let it finish or end it:

   ```sql
   SELECT a.pid, a.backend_type, a.state, a.xact_start, l.relation::regclass, l.mode, left(a.query, 80) AS query
   FROM pg_locks l
   JOIN pg_stat_activity a ON a.pid = l.pid
   WHERE l.relation IN ('customers'::regclass, 'authorities'::regclass)
     AND l.mode NOT IN ('AccessShareLock', 'RowShareLock');
   ```

Pods of the previous release may run next to it: the indexes change no result, and their statements use them as soon
as V16 commits.

## 16. Threads and the database pool

How many request and listener threads a pod runs, how they share the database pool, and what changes with requests
on virtual threads.

The historical order-flow measurements in this section used the full menu list and unversioned checkout.
To repeat that mix set `CATALOG=full CART_CONFIRM=legacy`. The current default fetches a restaurant list,
one menu and the cart version before payment. See [checkout measurements](checkout-benchmarks.md) for
the JFR comparison and the optional inbox latency gate. Keep the request mix fixed when measuring a thread cap.

### Connections: listener threads and the pool

With Kafka on, a pod runs 10 listener containers: the order consumer and the dead-letter listener
(`KAFKA_LISTENER_CONCURRENCY`, 3), and the six fulfilment and two after-sales listeners
(`FULFILMENT_LISTENER_CONCURRENCY`, which defaults to the same 3). That is 30 consumer threads per pod, up from 24
before the after-sales release (section 12) added its two listeners. A consumer thread holds a connection of the
primary pool (`onlineorder-db`) while it handles a record. The same pool serves the shared scheduler
(`TASK_SCHEDULING_POOL_SIZE`, 4 threads: outbox publisher, cleanup, partition maintenance, the metric reads), the
fulfilment deadline poller and the after-sales poller (one transaction at a time each; the refund gateway call holds
no connection) and every HTTP request. A request for its login's own data (the cart, a checkout, the order and notification lists, the
consoles) borrows no connection to find its customer while the session remembers the customer id: the database is
asked for it on the session's first such request and again once that read is 5 minutes old (docs/correctness.md
"Security and Abuse Controls"). The three reads of `GET /cart` (the cart, its lines and their menu items) share one
connection.

| | `DATABASE_POOL_MAX_SIZE` per pod | Consumer threads per pod | Pods |
| --- | --- | --- | --- |
| local (`application.yml`) | 30 | 30 | 1 |
| base | 18 | 30 | 2-3 (HPA) |
| staging | 18 (from base) | 30 | 1-2 |
| prod | 20 | 30 | 3-6 |

Kafka limits how many of them have work: every topic has `KAFKA_ORDER_TOPIC_PARTITIONS` (3) partitions, and a group's
partitions are spread over its consumers on all pods, so the whole cluster has at most 30 consumer threads with
partitions (10 x 3), however many pods run: 5-10 per pod when prod's 3-6 pods share them evenly. The case to watch is
a pod that holds most partitions (the only pod up, the others restarting, or an uneven assignment) while its topics
have a backlog, for example after a Kafka outage or a consumer restart. If its consumers took the connections,
requests would wait up to `DATABASE_POOL_CONNECTION_TIMEOUT_MS` (2000) and answer 503, and a consumer that timed out
would retry the record as a transient failure for up to `KAFKA_LISTENER_TRANSIENT_RETRY_TIMEOUT` (5m) before
dead-lettering it; `OnlineOrderHikariPendingSustained` and `OnlineOrderHikariConnectionTimeouts` would show it.

Measured on 2026-10-21 with `load-tests/order-flow.js` (build of 69ab24f; the later after-sales commits add one
statement per notified after-sales event). One backend with Kafka on, which is the pod holding every partition, on
Java 17 with requests on Tomcat's 200 platform threads (before "Request threads: virtual threads" below): 1 GB heap
on a 15-core machine shared with k6 and the Compose services, no read replica (the primary pool served every read),
`SECURITY_RATE_LIMIT_ENABLED=false` and `FULFILMENT_ACCEPT_TIMEOUT=30s`, so the merchant timeout
cancelled and refunded every paid order and the order, merchant and after-sales topics all carried records: 7 of the
10 listeners had work (21 threads at concurrency 3, 9 at 1). The script never accepts an order, so the two delivery
listeners and the DLT listener stayed idle. Each run: 90 s at a fixed number of VUs, fresh users, the actuator
scraped every second; "inbox p95" is the time from the payment to the merchant inbox row (`merchant_orders`), which
shows whether the consumers keep up. The 100-VU runs (about 285 req/s) left the pool idle in all three
configurations and are not listed. In that build every cart, checkout and order-list request began with a customer
lookup on a connection of its own; the customer id in the session (above) came later.

| VUs | Pool / concurrency | req/s | p95 / p99 ms | Errors | Pending avg / max | Acquire p99 | Timeouts | Inbox p95 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 300 | 30 / 3 | 820 | 82 / 270 | 0 | 0.9 / 13 | 11 ms | 0 | 0.6 s |
| 300 | 20 / 3 | 835 | 72 / 113 | 0 | 2.5 / 26 | 15 ms | 0 | 0.6 s |
| 300 | 20 / 1 | 838 | 70 / 95 | 0 | 0.5 / 21 | 1 ms | 0 | 0.7 s |
| 500 | 30 / 3 | 1123 | 544 / 900 | 0 | 27 / 90 | 179 ms | 0 | 1.9 s |
| 500 | 20 / 3 | 1120 | 556 / 876 | 0 | 47 / 146 | 268 ms | 0 | 2.2 s |
| 500 | 20 / 1 | 1156 | 505 / 833 | 0 | 32 / 115 | 224 ms | 0 | 44 s |
| 700 | 30 / 3 | 1168 | 920 / 1368 | 0 | 60 / 166 | 358 ms | 0 | 24 s |
| 700 | 20 / 3 | 1168 | 927 / 1416 | 0 | 82 / 185 | 447 ms | 0 | 28 s |
| 700 | 20 / 1 | 1207 | 851 / 1389 | 0 | 59 / 127 | 358 ms | 0 | 61 s |

With a backlog, 300 VUs, each run on a freshly started backend. "Real": the order events of 31,000 orders that no
consumer had seen (about 125,000 records over the four order-topic groups, full processing; the merchant events,
cancellations and refunds they caused followed during the run), drained in the first 60 s. "Replay": fresh consumer
group ids (`auto-offset-reset: earliest`), so every listener re-read its topic's history, about 1.8 million records,
each a `processed_events` dedup hit (one short transaction); it was still running when the run ended, since none of
the orders placed meanwhile reached the merchant inbox.

| Backlog | Pool / concurrency | req/s | p95 / p99 ms | Pending avg / max | Active avg | Acquire p99 | Timeouts |
| --- | --- | --- | --- | --- | --- | --- | --- |
| none | 20 / 3 | 816 | 87 / 235 | 2.2 / 49 | 8.6 | 34 ms | 0 |
| real | 20 / 3 | 792 | 116 / 483 | 6.8 / 84 | 12.6 | 67 ms (90 ms while it drained) | 0 |
| replay | 30 / 3 | 802 | 93 / 213 | 3.2 / 25 | 26.1 | 6 ms | 0 |
| replay | 20 / 3 | 809 | 94 / 219 | 8.5 / 60 | 19.3 | 22 ms | 0 |
| replay | 20 / 1 | 826 | 77 / 158 | 0.4 / 10 | 12.9 | 1 ms | 0 |

What it shows:

- No run had a Hikari timeout, a failed request, a transient listener retry or a dead letter, prod's 20 connections
  included. The worst acquire p99, 447 ms in the CPU-bound 700-VU run, stays far below the 2000 ms timeout.
- A pool of 20 instead of 30 changes where requests queue, not what they get: throughput, p95 and p99 stay within a
  few percent at every load. From 500 VUs the machine's CPU (97% busy) is the limit, and the smaller pool only holds
  more of the waiting requests.
- Busy consumers do not lock requests out. A consumer thread borrows a connection for one record's transaction and
  returns it before it takes the next record (a connection was held 2-10 ms on average across all borrowers here),
  and HikariCP hands a returned connection to the threads already waiting. Under the replay, the 20 connections were
  in use 97% of the time (19.3 active on average, a thread waiting in 91% of the samples), yet connections were
  handed out within 22 ms at p99. The real backlog, heavier per record, cost more (p99 483 ms against 235 ms without a
  backlog) and stayed far from the timeout as well.
- `FULFILMENT_LISTENER_CONCURRENCY=1` relieves the pool, but on a pod that holds every partition, the one case where
  the pool is at risk, one thread per listener does not keep up: at 500 VUs (165 checkouts/s) merchants saw paid
  orders 44 s late at p95, against 2.2 s with 3 threads.

Recommendation: keep prod at `DATABASE_POOL_MAX_SIZE=20` and `FULFILMENT_LISTENER_CONCURRENCY` at its default of 3,
with no change under `deploy/`. Lowering the concurrency would trade a pool risk that did not show for consumer lag
that did. Raising the pool does not help either, since requests got the same latency from 30 connections. If
`OnlineOrderHikariConnectionTimeouts` fires, check the pod's CPU throttling first (it lengthens every transaction)
and only then the pool, within the connection budget of section 4 (prod: 8 x 21 = 168 at a rollout's peak). The limits
of this measurement: a prod pod has 2 CPUs (limit) and read replicas for the read-only endpoints, where this backend had
15 cores to share and served every read from the primary. A throttled pod holds each connection longer, so its acquire
times can be higher than these at a far lower request rate. With 200 request threads, at most 200 requests were in
progress and the others queued in Tomcat; on virtual threads every DB-bound request in progress waits on the pool
(below), so a saturated pool has more of them pending. The delivery and DLT listeners (9 threads at concurrency 3) had
no records. Base and staging now have 18 connections (section 4, "Connection budget"), which none of these runs had;
section 4 compared 18 with 30 at a pod's CPU limit, but without a backlog. Watch acquire p99 and pending on the
dashboard during the first rollout to staging, which has the real pod limits and a replica.

### Request threads: virtual threads

Tomcat handles the requests of the application port (8080) on virtual threads, `tomcat-handler-N`
(`VirtualThreadsConfig`: a `TomcatProtocolHandlerCustomizer` that gives Tomcat a `VirtualThreadExecutor`, as Spring
Boot's own customizer would). Everything else keeps its platform threads: the `@Scheduled` jobs on the shared
`scheduling-` pool, the Kafka listener containers, the application's own executors (pollers, push and replica-lag
threads, refund gateway, the password-hash threads below) and the management server on its own port
(`MANAGEMENT_SERVER_PORT`, 8081 on Kubernetes: probes and scrapes), whose child context does not apply the
customizer. `spring.threads.virtual.enabled` stays unset because it would also replace the 4-thread scheduler with a
`SimpleAsyncTaskScheduler`, which runs every fixed-delay job on its one scheduler thread, so the hourly cleanup would
hold up the outbox publisher again.

`WEB_VIRTUAL_THREADS_ENABLED=false` (`app.web.virtual-threads.enabled`, read at startup) is the kill switch: requests
go back to Tomcat's own pool, and `SERVER_TOMCAT_THREADS_MAX` (200) and `SERVER_TOMCAT_THREADS_MIN_SPARE` (10), which
otherwise size only the management port's pool, apply to 8080 again.

Under overload, no thread count caps the requests in progress on 8080, only `SERVER_TOMCAT_MAX_CONNECTIONS` (8192,
open push streams included); the rate limits are per-client buckets on logins, signups and writes and limit no read.
Every DB-bound request in progress waits on the pool at once, and one that gets no connection within
`DATABASE_POOL_CONNECTION_TIMEOUT_MS` (2000) answers `503`: `hikaricp_connections_pending` can grow past what 200
threads allowed, and `OnlineOrderHikariPendingSustained` and `OnlineOrderHikariConnectionTimeouts` fire as before.
Password hashing alone has a cap of its own (below): a login, a signup or a staff provisioning beyond it answers `503`
at once.

The virtual threads run on carrier threads, as many as the JVM sees CPUs: the CPU limit rounded up (the CPU request
does not count), so 2 in the Kubernetes pods. JDK 21 does not time-slice virtual threads, so request code that
computes for long keeps its carrier until it ends. A virtual thread that blocks while it holds a monitor stays on its
carrier too (pinned). Three request paths did that and no longer do:

- `SnowflakeIdGenerator` (a checkout's order number; it sleeps out a backward clock step of up to
  `APP_IDS_MAX_CLOCK_BACKWARD`, 50ms) and `PartitionMetricsBinder` (the partition gauges' queries, when a scrape
  reaches 8080) take a `ReentrantLock` instead of `synchronized`.
- `TwoLevelCache.get` loads a catalog miss (the Redis read, then the database) outside Caffeine's map lock, into a
  future the other callers of the key wait on (docs/correctness.md "Catalog Caching").

Password hashing is kept off the carriers. A BCrypt hash or check is CPU work that would keep its carrier for its
whole length, so the `PasswordEncoder` bean (`OffCarrierPasswordEncoder`) runs every hash and check on platform
threads of its own, `password-hash-N`, while the request's virtual thread waits parked in `Future.get`, which frees
its carrier: a login's check, a signup's hash and the hash of a new staff login. By default the pool uses one
thread per CPU visible to the JVM, started on demand and ended after 60 s idle. `PASSWORD_HASH_THREADS`
(`app.security.password-hash-threads`) is a startup cap. Zero keeps the default, a positive value limits
workers to the smaller of that value and the CPU count, and a negative value fails startup. The queue stays
at 32 places per CPU, so a 2-CPU pod takes 66 passwords at the default and 65 with one worker. A lower cap
can make logins wait longer. One more is refused at once: the login, the signup or the staff
provisioning answers `503 SERVICE_UNAVAILABLE` with `Retry-After: 1` and logs "Password hashing busy, answered 503:
..." (section 1), and no account is written and no failed attempt counted. The pool's meters are there with
admission on or off: `onlineorder_password_hash_threads` (the thread limit, which admission lowers under pressure,
section 17), `onlineorder_password_hash_active` and `onlineorder_password_hash_waiting` (hashes and checks running
and queued) and `onlineorder_password_hash_rejected_total` (the refusals); the dashboard plots them in
"Password-hash threads". A login and a signup hold no pooled connection while they wait for a thread (the signup
hashes before its transaction begins, and the login's check runs in none); an admin's staff provisioning hashes
inside its transaction and holds one. `load-tests/stock-race.js`, whose buyers all sign in at the same moment,
repeats a sign-in that got this `503`.

What still pins: Tomcat 11.0.30 waits with `Object.wait` inside `synchronized` when a request body has not fully
arrived as the application reads it, or when the socket's send buffer is full because the client reads slowly, and
kafka-clients waits the same way for topic metadata it does not have yet (up to `KAFKA_PRODUCER_MAX_BLOCK_MS`, 5s)
when an admin replays a dead letter. JDK 21 lends the pod an extra carrier for each such wait, up to 256 carriers
(`jdk.virtualThreadScheduler.maxPoolSize`); beyond that, requests wait for one of those waits to end. ingress-nginx
buffers request bodies by default, so slow uploads mostly come from clients that reach a pod without the ingress
(docs/limitations.md). It does not buffer responses by default, so the main Ingress (`deploy/k8s/base/ingress.yaml`)
sets `proxy-buffering: "on"`, and nginx instead of the pod waits for a client that reads slowly.
One more pin gets no extra carrier: a login that arrives with a valid session cookie makes
two Redis calls while Spring Security holds that session's mutex (`migrateSession()`, `AppConfig`): the `DEL` of the
old session, then a lookup of its id when the new session is created. Each can take up to the 500 ms command
timeout; a hung Redis ends it at the first. `changeSessionId()` would keep Redis out of the mutex, but
`RedisSessionRepository` then renames the key at commit with a plain `RENAME`, which fails the second of two logins
sent with the same cookie.

Measured on 2026-12-01, before password hashing moved to the password-hash threads and before the session remembered
the customer id: in these runs a login's BCrypt check ran on its request thread, in (c) on a carrier that it kept
until it ended, and every cart, checkout and order-list request began with a customer lookup on a connection of its
own. One run per row: the order flow (`load-tests/order-flow.js`, its default closed loop with a login in every
iteration: `LOGIN=always`, no `RATE`) against (a) master on Java 17, (b) the Java 21 branch with
`WEB_VIRTUAL_THREADS_ENABLED=false` and (c) the same build with virtual threads. Each run had a fresh PostgreSQL (on
tmpfs), Redis and Kafka in a compose project of its own, the demo seed, a 1 GB heap,
`SECURITY_RATE_LIMIT_ENABLED=false`, `FULFILMENT_ACCEPT_TIMEOUT=30s`, `CLEANUP_INITIAL_DELAY_MS=900000`, Micrometer's
long-task timer for requests (`management.metrics.observations.include-active-long-task-timer=true`, off by default)
and a 60 s warm-up at 100 VUs, then a 20 s ramp and 90 s at the VUs below. The numbers cover the last 80 s, except
"Failed" (ramp and plateau) and the inbox delay (every paid order of the run). k6, the JVM and Docker shared one
15-core laptop whose CPU was fully busy in every run, so the JVM had 15 carriers, not a pod's 2. "In progress" is the
average number of requests in progress (the request timer's total time per second); "Waiting" counts threads waiting
for one of the 30 connections: requests, plus the Kafka consumers, pollers and scheduled jobs that share the pool.

| VUs | Build | req/s | p50 / p95 / p99 (ms) | p99 login / menus (ms) | p99 cart / checkout / orders (ms) | In progress | Platform threads (max) | Waiting (avg / max) | Failed |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 500 | (a) Java 17 | 1,170 | 28 / 486 / 688 | 834 / 133 | 174 / 204 / 189 | 94 | 366 | 11 / 76 | 0 |
| 500 | (b) Java 21, switch off | 1,169 | 30 / 480 / 702 | 844 / 144 | 172 / 213 / 202 | 95 | 369 | 13 / 52 | 0 |
| 500 | (c) virtual threads | 1,202 | 54 / 199 / 315 | 409 / 104 | 287 / 342 / 285 | 82 | 189 | 27 / 101 | 0 |
| 700 | (a) Java 17 | 1,256 | 154 / 694 / 861 | 984 / 272 | 337 / 363 / 355 | 193 | 366 | 44 / 128 | 0 |
| 700 | (b) Java 21, switch off | 1,249 | 155 / 705 / 878 | 1,021 / 260 | 344 / 360 / 368 | 197 | 369 | 42 / 152 | 0 |
| 700 | (c) virtual threads | 1,245 | 154 / 663 / 1,015 | 1,289 / 110 | 965 / 1,021 / 963 | 266 | 189 | 223 / 288 | 5 |

- (a) to (b), Java 21 with the branch's other changes (the `ReentrantLock`s, the cache loader, `micrometer-java21`)
  but the switch off, changed nothing measurable.
- Virtual threads did not raise throughput. They replaced Tomcat's 200 workers with 15 carriers: 189 platform
  threads instead of 369.
- At 500 VUs the p95 and p99 fell by more than half, all through the logins (p99 844 to 409 ms; every request above
  the p95 of (a) and (b) was a login). Without the logins the p95 rose from 126 to 170 ms: the DB-bound requests'
  p99 rose by 41-66%, and the median of all requests from 30 to 54 ms.
- At 700 VUs, where (a) and (b) had all 200 threads busy in nearly every sample (193-197 requests in progress, about
  74 more queued in Tomcat), requests on virtual threads no longer queue for a thread. The menus, served from the
  cache, answered 2.4 times faster at p99, but the DB-bound requests queued on the pool instead: 223 threads waiting
  on average instead of 42, Hikari's acquire p99 in its 626-716 ms bucket instead of 224-246 ms, the DB-bound p99
  2.6-2.8 times as long, and 3 requests (two `POST /cart`, one checkout) answered `503` after their 2 s. Two
  follow-ons came from them: an iteration whose only cart add had failed checked out an empty cart (`400`), and the
  user whose checkout failed got a `409` on the next iteration's first cart add (the unpaid items were still in the
  cart). The merchant inbox, whose consumers share the pool, fell further behind: p95 8.5 s instead of 6.7.
- A second run of (c) at 700 VUs, with JFR (`jdk.VirtualThreadPinned` at a 0 ms threshold, `jdk.JavaMonitorEnter` at
  1 ms, `jdk.JavaMonitorWait` at its default 20 ms) and `-Djdk.tracePinnedThreads=short`, came close to the first:
  DB-bound p99s of 979 / 1,076 / 1,016 ms and 209 / 285 threads waiting, with no failed request. In
  237 s it recorded no pinned park and no `Object.wait` of 20 ms or more on a virtual thread. Virtual threads waited
  1 ms or more to enter a monitor 79 times (median 2 ms, at most 17 ms, 232 ms in all), each keeping its carrier
  meanwhile. Every such monitor was library or JDK code reached from a request: Netty's selector wakeup under
  Lettuce, mostly for Spring Session (42); Tomcat (25, 19 of them registering or unregistering a request processor
  in JMX, which `server.tomcat.mbeanregistry.enabled` turns on); Micrometer's long-task timer (4, switched on for the
  measurement); commons-logging (3); `SecureRandom` under `UUID.randomUUID` (3); Spring's annotation cache (1); and
  the `ConcurrentHashMap` bin where `TwoLevelCache.get` installs its future (1).

One run per row on a laptop: differences of a few percent are noise. The JVM of these runs had 15 carriers, so they
do not show a pod's 2. Virtual threads stay on; `WEB_VIRTUAL_THREADS_ENABLED=false` switches back where the DB-bound
requests' tail matters more.

`load-tests/bench/run.sh <label>` takes such a run (usage in its header): a compose project of its own
(`load-tests/bench/compose.yml`: PostgreSQL on tmpfs, Redis and Kafka), the settings and the warm-up, ramp and
plateau above, and the run's files in the git-ignored `load-tests/bench/runs/<label>/`. `MODE=host JAR=<jar>` runs the
JVM on the host with a 1 GB heap, as for the rows above but without the long-task timer. `MODE=pod IMAGE=<image>`
runs it as one container with a base pod's limits (2 CPUs, so 2 carriers, and 1Gi), base's pool of 18 and the image's
heap (the pod runs of 2026-12-03 below had the 30 connections base had then, and the 75% heap, 768 MiB) and the actuator
on its own port, after a warm-up at 30 VUs. `LOGIN=once` lets a virtual user keep its session where the default,
`always`, signs in at the start of every iteration (a new session, which reads its customer once), `RATE` starts
iterations at a fixed rate in place of the closed loop, and `WEB_VIRTUAL_THREADS_ENABLED=false` gives the other side
of the comparison. `python3 load-tests/bench/summarize.py <run directories>` prints one row per run over the same
last 80 s; "In progress", "Platform threads (max)" and the average "Waiting" are not among its columns.

Measured again on 2026-12-03 with that script, on the same laptop: the build before the password-hash threads and the
remembered customer id (`dd644c7`) against the build with both (`d55136c`, which also reads the cart lines once per
checkout and stores the idempotency result before it takes stock). The two builds of a pair ran one after the other,
each on a new stack. The numbers cover the plateau's last 80 s, the inbox delay every paid order of the run. No
request failed in any of these runs, and none waited the 2 s for a connection. "Connections borrowed" counts every
borrow from the pool, those of the Kafka consumers and the pollers included.

In one container with a pod's limits (`MODE=pod`: 2 CPUs, so 2 carriers and, after the change, 2 password-hash
threads):

| Load | Build | req/s | p50 / p95 / p99 (ms) | Login (ms) | Every other request (ms) | p99 menus / cart / checkout / orders (ms) | App CPUs | Connections borrowed per s | Inbox delay p95 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 50 VUs, a login in every iteration | before | 131 | 4 / 172 / 331 | 70 / 241 / 380 | 3 / 155 / 319 | 310 / 305 / 382 / 295 | 1.29 | 506 | 0.49 s |
| the same, a second run | before | 132 | 4 / 151 / 238 | 68 / 213 / 294 | 3 / 133 / 228 | 204 / 229 / 231 / 233 | 1.31 | 505 | 0.50 s |
| the same | after | 141 | 2 / 74 / 135 | 59 / 145 / 196 | 1.6 / 5.3 / 24 | 25 / 24 / 20 / 17 | 1.41 | 473 | 0.50 s |
| 28 iterations/s on kept sessions (`VUS=150 RATE=28 LOGIN=once`) | before | 169 | 1.8 / 4.5 / 7.4 | none sent | 1.8 / 4.5 / 7.4 | 4.7 / 6.5 / 10.9 / 5.9 | 0.51 | 697 | 0.50 s |
| the same | after | 168 | 1.7 / 4.6 / 7.4 | none sent | 1.7 / 4.6 / 7.4 | 4.8 / 6.0 / 11.3 / 5.6 | 0.47 | 577 | 0.50 s |

On the host JVM with the laptop's 15 CPUs (`MODE=host VUS=500`, a login in every iteration), two pairs. The CPU was
fully busy (the JVM used 10.5-11.1 cores, k6 and the containers the rest) and about 28 of the 30 connections were in
use:

| Pair | Build | req/s | p50 / p95 / p99 (ms) | Login (ms) | p99 menus (ms) | p99 cart / checkout / orders (ms) | Waiting (avg / max) | Connections borrowed per s | Inbox delay p95 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| 1 | before | 1,095 | 79 / 334 / 545 | 190 / 502 / 720 | 86 | 507 / 550 / 510 | 65 / 171 | 2,714 | 7.0 s |
| 1 | after | 1,081 | 75 / 405 / 635 | 317 / 666 / 792 | 117 | 359 / 358 / 307 | 51 / 136 | 1,861 | 44.9 s |
| 2 | before | 1,138 | 72 / 267 / 414 | 171 / 396 / 552 | 72 | 369 / 410 / 375 | 57 / 139 | 2,809 | 5.6 s |
| 2 | after | 1,170 | 61 / 233 / 329 | 194 / 342 / 423 | 93 | 232 / 257 / 210 | 40 / 165 | 2,098 | 41.7 s |

- With 2 carriers, the logins' BCrypt checks were what every other request waited for. About 19 logins a second at
  some 50 ms of hashing each kept one of the two carriers busy on average, and both whenever two logins overlapped.
  With the checks on the password-hash threads, every request but the login went from a p95 of 133-155 ms to 5 ms and
  from a p99 of 228-319 ms to 24 ms. The logins got faster too (p95 213-241 to 145 ms), and the 50 users sent 7% more
  requests. The container was not out of CPU in either build (1.3-1.4 of 2). One "after" run stands against two
  "before" runs: a first "after" run was cut by the laptop going to sleep and is left out.
- On kept sessions nothing waited in either build, so the latencies are the same. The remembered customer id shows as
  work not done: 697 to 577 connections borrowed a second (17% fewer, about one for each signed-in request: an
  iteration's two cart adds on average, its checkout and its order list), the application's CPU from 0.51 to 0.47 of a
  core and PostgreSQL's from 0.25 to 0.23. That is room on the pool, not a faster answer at this load. (The same sleep
  interrupted the warm-up of this pair's "before" run; its plateau ran after the laptop woke.)
- At 500 VUs on the busy laptop the change moved the waiting and did not remove it; the throughput did not change.
  Both pairs agree on four things. The DB-bound requests' p99 fell by 29-44%: each borrows one connection fewer, the
  pool lent 25-31% fewer in all, and Hikari's acquire p99 fell by one histogram bucket (358 to 246 ms, 246 to 157 ms).
  The cached menus' p99 rose by 29-37%. The login's median rose (190 to 317 ms, 171 to 194 ms). And a paid order
  reached the merchant inbox in 42-45 s (p95) instead of 5.6-7.0 s. The pairs disagree on the login's tail, and with
  it on the p95 and p99 of all requests (worse in pair 1, better in pair 2).
- The inbox delay is the cost to know. At this load the BCrypt checks alone took about 8 of the JVM's 11 cores (some
  160 a second at about 50 ms each, estimated from the CPU per request with and without logins). Before, hashing and
  request code shared the 15 carriers, which capped what the request side took from the Kafka consumers, the pollers
  and the outbox publisher on their platform threads. After, 15 password-hash threads and 15 carriers compete with
  them. In both pairs the accept-timeout poller fired 11-14 deadlines a second on the plateau instead of 20-23, and
  30-40 once k6 had stopped; no consumer group rebalanced. The CPU per thread was not recorded, so this cause is
  inferred from the thread counts, not measured. The container runs, which had CPU to spare, show no such delay (0.5 s
  in both builds). Fewer password-hash threads than CPUs would leave the background more room and make logins wait
  longer; that was not measured.
- The "before" rows of this day are slower than row (c) of 2026-12-01 at the same 500 VUs (cart p99 369-507 ms against
  287 ms), so rows compare only within a pair. 700 VUs, and the container with the switch off, were not measured
  again.

How to see it:

- `jvm_threads_virtual_pinned_seconds` (`micrometer-java21`, from JFR's `jdk.VirtualThreadPinned`): virtual threads
  that parked for 20 ms or more while pinned, such as a sleep or socket I/O inside `synchronized`. The dashboard plots
  it in "Platform threads and virtual-thread pinning". JDK 21 reports neither an `Object.wait` nor a wait to enter a
  monitor there; JFR's `jdk.JavaMonitorWait` and `jdk.JavaMonitorEnter` record those.
- A thread dump with the virtual threads: `jcmd 1 Thread.dump_to_file -format=json -overwrite /dumps/threads.json`
  (section 3). `Thread.print`, `jstack` and `kill -3` list platform threads only, the `password-hash-N` threads among
  them: a password being hashed shows there, and its request as a parked virtual thread in the JSON dump.

With the switch on, `tomcat_threads_config_max_threads`, `tomcat_threads_busy_threads` and
`tomcat_threads_current_threads` read -1 for 8080, where Tomcat has no pool of its own, and `jvm_threads_*` count
platform threads only. `tomcat_connections_*` and the request metrics are unchanged.

## 17. Merchant receipts and admission

### Observe the whole path

The operational objective is 95% of new paid inbox rows within two seconds. The timer records the difference
between the paid event timestamp and the inbox insertion timestamp only after commit. It excludes duplicate
deliveries, late payments filling an existing row, absent timestamps and negative durations. It cannot measure
client rendering or missing rows. Keep clocks synchronized across instances.

| Alert | Trigger and action |
| --- | --- |
| `OnlineOrderMerchantReceiptSlow` | Over five minutes fewer than 95% arrived within two seconds, with at least 20 estimated observations, sustained for two minutes. Compare consumer lag, oldest unpublished event age, DB waits and the password-hash threads (`onlineorder_password_hash_active` and `onlineorder_password_hash_waiting` against `onlineorder_password_hash_threads`). |
| `OnlineOrderMerchantReceiptMissing` | At least one payment captured over a minute ago still without a visible merchant row (one with `paid_at`) in the latest samples for a minute. Inspect the primary and consumer, even when the timer is quiet. |
| `OnlineOrderMerchantReceiptProbeStale` | An instance has no successful sample in over 120 seconds for a minute. Check the scheduler and primary before relying on the count. |

The Kafka-enabled monitor checks the primary every 30 seconds after a 10-second initial delay. It counts payments
from the previous 15 minutes older than 60 seconds without a matching merchant row with `paid_at`. Sixty seconds is
longer than a Kafka consumer group takeover (about 15 seconds with the consumers' 15 s session timeout, 47 seconds at
the client's default of 45 s; [measurements](resilience.md#takeover-with-a-15-s-consumer-session-timeout-2026-12-19))
and than the timer's largest
bucket (30 seconds), so a nonzero count means receipts that are stuck or lost (a stopped consumer group, an outbox
that cannot publish, a backlog of over a minute), not ones merely slow, which the timer and
`OnlineOrderMerchantReceiptSlow` cover. The price is detection time: a stopped consumer fires the alert about a
minute later than a two-second cutoff would: after 60 seconds, plus up to 30 until the next sample, plus the alert's
minute. Each instance observes the same database. Use the maximum count, never a sum. A failed read retains the
previous count and success timestamp. A sustained count need not refer to the same order. An older missing row can
age out. Use [the full audit query](../backend/src/main/resources/db/ops/missing_merchant_receipts.sql) for historical reconciliation.
Review the order, outbox, Kafka group and dead letters before retrying. No automatic replay runs on an alert.

Every instance runs the sample, and a payment stays in the window for 14 minutes, so each paid order is read about
28 times per instance. That was measured on PostgreSQL 16 with five million orders in both tables (2026-12-17, on a
laptop): a sample walks `idx_payment_receipt_watch` and probes the inbox once per payment, about a microsecond of CPU
each. At 10 orders a second it took 7 ms; at 150 a second (126,000 payments in the window) 53 ms and, with its two
parallel workers, 0.15 s of CPU, which for six instances is 3% of one database core. A transaction that held an old
snapshot open changed neither figure. One case costs more: while the window is more than a few percent of
`merchant_orders` (a database only hours old under that load), PostgreSQL may read the whole inbox instead, 0.5 s a
sample at five million rows without parallel workers. Measure again before running far more instances or orders.

Prometheus publishes `onlineorder_fulfilment_merchant_inbox_delay_seconds_bucket` (including `le="2.0"`),
`onlineorder_fulfilment_merchant_receipts_overdue` and `onlineorder_fulfilment_merchant_receipts_last_success_seconds`.
The overview dashboard shows the three together. Before applying V18 on a large existing PostgreSQL table, build
the index outside a transaction and verify its definition and validity. V18 skips the existing name.

```sql
CREATE INDEX CONCURRENTLY idx_payment_receipt_watch ON order_payments (captured_at, order_id);
SELECT indisvalid, pg_get_indexdef(indexrelid) FROM pg_index
WHERE indexrelid = 'idx_payment_receipt_watch'::regclass;
```

For V19 stop older refund workers first (section 12). For V20 and V20.1 see the
[merchant inbox rollout](fulfilment.md#fulfilment-apis) before upgrading producers; on a large `merchant_orders`
table it stops Flyway after V20 (`SPRING_FLYWAY_TARGET=20`) while the index is built concurrently.

### Optional per-instance admission

`ADMISSION_ENABLED` defaults to `false`. Test a canary under the expected login rate and CPU quota.
With it enabled the process checks its CPU utilization, the primary Hikari pool's waiting clients and the
largest reported Kafka consumer lag once a second. Two consecutive readings with CPU at least 70%, two
or more waiters or at least 100 lagging records reduce the BCrypt thread target by a quarter of its ceiling
(rounded down, at least one) to a floor of half the original ceiling rounded up. `PASSWORD_HASH_THREADS` can
cap that ceiling. The bounded waiting queue stays the same size.

The two checkout POSTs share a fair semaphore sized to 75% of the primary pool. Pressure reduces the limit
to two thirds of that ceiling (22 to 14 for a 30-connection pool). The limit controls requests entering the
controllers. It reserves no physical connections and never interrupts an admitted transaction. A request
waiting past `ADMISSION_CHECKOUT_WAIT_MS` (default 250, range 0–2000) gets `503 SERVICE_UNAVAILABLE`
and `Retry-After: 1`. Zero means no waiting when all slots are taken. Retry the same body and key.
Raising the wait lets short bursts queue before the transaction. It also delays rejection under sustained
overload. Compare the approximate queue length `onlineorder_admission_checkout_waiting`, checkout P99
and refusals under the same load. Leave enough time in the caller's timeout for the transaction itself.
Redis quotas and the hashing queue limit operate independently.

The gate adds no capacity. It chooses who waits, as runs against a build without it showed (2026-12-17). In a burst
it holds checkouts in front of the controllers, so other requests still find a connection (the slowest cart read of
a burst took under 0.2 s with the gate and 0.4 s to 1.5 s without), buyers wait longer, and whoever waits past the
limit is refused. At the 250 ms default that was 56% to 81% of a 460-buyer burst that the 2,000 ms maximum served
in full, as did no gate at all, and at 1,260 buyers the maximum itself refused 60 to 114 whom the pool alone
answered ([burst comparison](resilience.md#the-same-burst-without-the-gate-2026-12-17)). Under overload that lasts,
the gate is what keeps the receipts on time: one saturated 2-CPU pod refused about one checkout in five and held
the receipt P95 at 0.9 s, where the same pod without the gate took payments a third faster but delivered receipts
no faster (about 163 a second in both), so its inbox fell further behind for as long as the load lasted, by about
0.2 s every second: 16 s to 18 s when the 60-second plateau ended
([pod runs](checkout-benchmarks.md#sustained-overload-of-one-pod-with-and-without-the-gate-2026-12-17)). Only the
250 ms default was run under that load. Where logins are the load, the hash-worker limit has that effect alone and
the gate stays idle. So enable admission where a late receipt costs more than a refused checkout or a slower
sign-in.

The two limits recover separately. Calm means no pressure, no pool waiters and lag below 20 (so CPU below 70% or
unavailable); five calm samples in a row restore one eighth of the checkout ceiling (at least one slot, up to the
ceiling). Quiet means calm, CPU below 55% or unavailable and no queued hashes; five quiet samples in a row restore
one hash worker (up to the ceiling). So a login backlog holds the hash workers where the last cut left them (on a
2-CPU pod that is the floor of one, on purpose: one more busy worker there is half the CPU) but no longer holds back
the checkout limit, which below 70% CPU follows only the pool and the consumers.
A missing lag or pool metric contributes zero. The limits are local to each JVM and may diverge. Track
`onlineorder_password_hash_threads` (the hash workers, section 16), `onlineorder_password_hash_waiting`,
`onlineorder_admission_checkout_limit` and `onlineorder_admission_checkout_rejected_total` alongside login P99,
successful orders per second and receipts.
Compare [local measurements](checkout-benchmarks.md) before changing defaults. To disable, unset the flag and restart.

## 18. Optional controls and failover exercises

- Leave `STOCK_HOT_ITEM_IDS` empty for no additional per-item admission. For a known limited item, configure
  its numeric ID (comma-separated for several) and choose `STOCK_HOT_ITEM_CONCURRENCY` (default 2 per item
  per instance). A busy item causes an immediate `503 STOCK_BUSY`. Reuse the same key after the retry hint.
  Monitor this outcome separately from a global admission refusal or `409 OUT_OF_STOCK`. A cap can add
  retries without improving latency, so compare [mixed traffic](../load-tests/resilience/stock/README.md)
  with `--hot-limit 0` before enabling it. Unset the IDs and restart to revert.
- The optional `sentinel` profile needs `REDIS_SENTINEL_MASTER`, `REDIS_SENTINEL_NODES` and reachable
  addresses for data nodes. The defaults name lab services. Verify credentials and routing separately
  for any external deployment. [Redis recovery](../load-tests/resilience/redis/README.md) explains the
  replication window, Pub/Sub resubscription and cache counters. For a return to a direct endpoint,
  confirm the current primary and its address before removing the profile and restarting.
- For refund settings and the reopening alert, see section 12. For broker quorum, minimum ISR, consumer
  ownership and checks on outbox recovery, see [Kafka failover](../load-tests/resilience/kafka/README.md).
  These exercises use their own isolated deployment and leave the default Compose topology unchanged.

## 19. Restoring the database

A restored database goes back to an earlier moment, the restore point, while Kafka and Redis stay where they are, with
the events, sessions and prices of the minutes that are lost. The restore point in the commands is 2026-12-22 10:00 UTC:
the recovery target, or the moment `pg_dump` started.

1. Save the pods' logs if nothing else keeps them, because they go with the pods and step 9 needs them:
   `kubectl -n <ns> logs -l app.kubernetes.io/name=onlineorder --tail=-1 > lost-pods.log`.
   Then stop all pods, because a running one keeps writing and consuming:
   `kubectl -n <ns> scale deployment/onlineorder --replicas=0`, then
   `kubectl -n <ns> wait --for=delete pod -l app.kubernetes.io/name=onlineorder --timeout=120s`.
2. Save the order and refund events since the restore point, because no table names what was lost and the topics delete
   their events after a time (7 days by default). Each consumer ends with a `TimeoutException`, which is normal, and the
   `grep` drops the notice that the scripts of Kafka 4.2 and later print first.

   ```sh
   for topic in order-events after-sales-events; do
     bin/kafka-consumer-groups.sh --bootstrap-server "$KAFKA_BOOTSTRAP_SERVERS" --command-config client.properties \
       --group restore-audit --topic $topic --reset-offsets --to-datetime 2026-12-22T10:00:00.000Z --execute
     bin/kafka-console-consumer.sh --bootstrap-server "$KAFKA_BOOTSTRAP_SERVERS" --consumer.config client.properties \
       --group restore-audit --topic $topic --timeout-ms 10000 | grep '^{' > lost-$topic.jsonl
   done
   ```
3. Keep the old database if it can still be read, because step 9 can look there. Restore into a new, empty one as the
   application's user, who has to own the tables (section 9):
   `pg_restore --exit-on-error --no-owner --jobs=4 --dbname=onlineorder backup.dump`. Then run
   `psql -d onlineorder -c ANALYZE`, because a dump holds no planner statistics (a point-in-time recovery keeps them).
   `psql -d onlineorder -c 'SELECT max(created_at) FROM orders'` must show a time just before the restore point. If not,
   this is another database, or the restore point is a local time instead of UTC, and step 5 could cancel orders.
4. Set every consumer group to the end of its topic, because one that had not read the lost minutes would apply them.
   Repeat the loop while a group prints `Error:`: it still has a consumer and was not moved.

   ```sh
   for pair in order-events/onlineorder order-events/onlineorder-merchant order-events/onlineorder-timeout \
       order-events/onlineorder-dispatch order-events.dlt/onlineorder-dlt merchant-events/onlineorder-timeout-merchant \
       delivery-events/onlineorder-order-delivery delivery-events/onlineorder-notification-delivery \
       after-sales-events/onlineorder-merchant-aftersales after-sales-events/onlineorder-aftersales-notification; do
     bin/kafka-consumer-groups.sh --bootstrap-server "$KAFKA_BOOTSTRAP_SERVERS" --command-config client.properties \
       --topic "${pair%/*}" --group "${pair#*/}" --reset-offsets --to-latest --execute
   done
   ```
5. In `psql -d onlineorder`, move what came back past the lost minutes. Once the block has printed `COMMIT`, do not run
   it again, or the deadlines move twice.
   - The sequences go above every id used so far, or new orders get the ids that events of lost ones still carry, and
     new cases their [refund keys](after-sales.md#refund-execution). Take more than 1000000 if more ids were used, and
     add it once more for each further restore of the same or an older backup.
   - The events of the last hour go out again, or a paid order whose event was still unread at the restore point never
     reaches its restaurant. Consumers skip what they applied before. Take longer if a group was further behind.
   - The deadlines move by the length of the outage and 15 minutes for the steps up to the `order.accepted` lines of
     step 9; take more if these need longer. Otherwise the start cancels the orders that waited for their restaurant,
     and the refund requests whose answer fell due are paid. The `INSERT` adds a deadline that was still an unread
     event. An unpaid order whose first event was still unread keeps its old deadline and is cancelled once that has
     passed, which moves no money.

   ```sql
   BEGIN;
   SELECT setval(format('%I.%I', schemaname, sequencename)::regclass, coalesce(last_value, 0) + 1000000)
   FROM pg_sequences WHERE schemaname = 'public';
   UPDATE outbox_events SET status = 'PENDING', attempts = 0, published_at = NULL, updated_at = now() AT TIME ZONE 'utc'
   WHERE status = 'PUBLISHED' AND published_at > timestamp '2026-12-22 10:00:00' - interval '1 hour';
   SELECT now() AT TIME ZONE 'utc' - timestamp '2026-12-22 10:00:00' + interval '15 minutes' AS shift \gset
   UPDATE order_deadlines SET due_at = due_at + interval :'shift';
   UPDATE merchant_orders SET accept_by = accept_by + interval :'shift' WHERE status = 'PAID';
   INSERT INTO order_deadlines (order_id, deadline_type, due_at, created_at, updated_at)
   SELECT order_id, 'ACCEPT', accept_by, now() AT TIME ZONE 'utc', now() AT TIME ZONE 'utc'
   FROM merchant_orders WHERE status = 'PAID' AND accept_by IS NOT NULL ON CONFLICT DO NOTHING;
   UPDATE after_sales_cases SET deadline_at = deadline_at + interval :'shift' WHERE deadline_at IS NOT NULL;
   UPDATE merchant_after_sales_cases SET deadline_at = deadline_at + interval :'shift' WHERE deadline_at IS NOT NULL;
   COMMIT;
   ```
6. Mark the payments that the refund provider has paid back since the restore point, because the database has forgotten
   it. An order that was cancelled and refunded in the lost minutes is paid again here. Cancelling it once more, by hand
   or by its deadline, opens a new case and so a new refund key, and the provider would pay a second time. Put the
   provider's refunds since the restore point whose key begins with `after-sales-case:` (a longer list does no harm)
   into this statement:

   ```sql
   UPDATE order_payments SET amount = 0, provider_reference = provider_reference || ' (refunded before the restore)'
   FROM (VALUES
     ('<payment reference>', '<refund key, after-sales-case:...>')
   ) AS refunded (payment, refund_key)
   WHERE provider_reference = payment AND NOT EXISTS (SELECT 1 FROM refunds WHERE gateway_key = refund_key)
   RETURNING order_id;
   ```

   With nothing left of the payment, the application gives a further refund of it up before it asks the provider
   (section 12), also when an admin retries it, and refuses the customer another request. A refund that came back with
   the database keeps its key and is not paid twice, so the statement leaves its payment alone. Refunds made by hand
   have no such key: check those orders one by one. If the list is not there yet, hold all refunds back: set
   `AFTER_SALES_POLLER_ENABLED=false` in step 8 as well, and remove it once this statement has run
   (`OnlineOrderDeadlinesOverdue` may fire meanwhile). The simulated provider has no such list: its ledger went back
   with the database.
7. Delete the sessions, which remember customer ids (section 6), and the catalog cache, which can hold later prices:
   `redis-cli --scan --pattern 'onlineorder:session:v2:*' | xargs -r redis-cli UNLINK`, then the same with
   `onlineorder:cache:*`.
8. Switch the read replicas off until they are rebuilt from this primary: one of the lost primary is ahead of it, so the
   routing takes it for fresh (section 11). `kubectl -n <ns> set env deployment/onlineorder DATABASE_REPLICA_URLS=`
   overrides the ConfigMap, and `DATABASE_REPLICA_URLS-` in its place removes the override later. Set `DATABASE_URL` the
   same way if the database has a new address or name. Start with
   `kubectl -n <ns> scale deployment/onlineorder --replicas=1`; the autoscaler takes over from there. Do the
   cancellations of step 9 at once. Soon after the start,
   `psql -d onlineorder -f backend/src/main/resources/db/ops/missing_merchant_receipts.sql` must list nothing. If an
   order stays, a group was further behind: run the outbox statement of step 5 again with a longer time. The same goes
   for a refund request that the `SELECT` below lists. Repeat the block until it lists none: its `UPDATE` gives those
   that reached their restaurant only now the moved deadline, or the page takes them for late and they are paid without
   the restaurant's answer:

   ```sql
   SELECT c.id, c.order_id FROM after_sales_cases c WHERE c.kind = 'CUSTOMER_REQUEST'
   AND NOT EXISTS (SELECT 1 FROM merchant_after_sales_cases m WHERE m.case_id = c.id);
   UPDATE merchant_after_sales_cases m SET deadline_at = c.deadline_at
   FROM after_sales_cases c WHERE c.id = m.case_id AND m.deadline_at < c.deadline_at;
   ```
9. Settle what was lost. If the old database can still be read, look there first. Otherwise
   `jq -r '[.occurred_at, .data.order_no, .sequence, .event_type, .data.customer_id, .data.total_price, .data.order_id // .aggregate_id, .data.case_id, .data.kind] | @tsv' lost-*.jsonl | sort`
   lists it, with the id of the order and, for a refund, the id and the kind of its case last. The backup can have what
   the lines from before the restore point say: look it up. Of the lines from after it, an `order.` line of sequence 1
   is the first event of its order, so this order is gone. The others exist. In this order:
   - Cancel again, right after the start, each order that step 6 printed, whatever its lines say and also without any,
     unless it is `COMPLETED` or has an `order.completed` line. Then cancel the other existing ones with an
     `order.cancelled` line. Their restaurants see them open again, and nobody can cancel a `PREPARING` order.
   - Take every other order that exists through its `order.` lines again, those with an `order.accepted` line first:
     they wait for their restaurant again and are cancelled when the moved deadline passes. One that was marked as paid
     in these minutes but that the start cancelled (step 5) has to be placed again first.
   - Do the same for the refund requests (`CUSTOMER_REQUEST`) and their `aftersales.` lines. One that was rejected, got
     an offer or was withdrawn is open again and can be paid once its moved deadline passes. One with an
     `aftersales.case_opened` line is gone: unless it was paid (`aftersales.case_refunded`), its customer has to make it
     again.
   - Settle the gone orders with their customers. One whose first line is `order.paid` was paid. Before you pay it back,
     look for its refund in the provider's list. The case, and so the refund key, is in its `aftersales.` lines or in
     the log line
     `Refund ... of case ... (order ...) succeeded`.

   What had not left the outbox is at most in the application log: a checkout is there as `Checkout completed`, with the
   order id. Sign-ups and admin changes are undone too: a login deactivated since is active again.

Rehearsed as written on 2026-12-22, twice from one backup, with PostgreSQL 16.16, Redis 7.4 and Kafka 3.9.2 in
containers, while most consumer groups had not read the lost minutes: every waiting order reached its restaurant,
nothing was notified twice and no dead letter appeared. With the offsets left alone instead, two lost orders stood at
their restaurants, three orders had another status there than their own, and five dead letters appeared. Without step 6,
an order refunded in the lost minutes was refunded again when its deadline passed (for this the simulated provider kept
its ledger over the restore, and its rule of one refund per payment was off). Not rehearsed: `kubectl`, the Kafka
scripts themselves (a stand-in made their client calls), a point-in-time recovery from WAL, and read replicas.
`pg_dump`, `pg_restore` and `ANALYZE` of 2,000,000 orders (a dump of 866 MB) took 14.5 s, 34.7 s and 7.4 s on a laptop
with `fsync` off; these are not recovery times.
