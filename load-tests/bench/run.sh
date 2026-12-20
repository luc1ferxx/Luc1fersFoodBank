#!/usr/bin/env bash
# One measured run of load-tests/order-flow.js on a fresh stack of its own (compose.yml next to this file, compose
# project onlineorder-order-bench), taken the way the rows of docs/operations.md "Threads and the database pool" were:
# start PostgreSQL, Redis and Kafka, start the application, warm it up (discarded), run the plateau while sampling
# the actuator every second and the containers' CPU, read the inbox delay of the run's paid orders from PostgreSQL,
# stop the application and remove the stack. Those runs also had Micrometer's long-task timer for requests on, which
# no number here needs; this script leaves it off. summarize.py turns run directories into one row each.
#
#   MODE=host JAR=backend/build/libs/OnlineOrder-0.0.1-SNAPSHOT.jar VUS=500 load-tests/bench/run.sh before-500
#   MODE=pod IMAGE=onlineorder-bench:before VUS=200 RATE=30 LOGIN=once load-tests/bench/run.sh before-pod-30
#   python3 load-tests/bench/summarize.py load-tests/bench/runs/before-*
#
# <label> (lowercase letters, digits, dots, dashes) names the run's directory, load-tests/bench/runs/<label>, which is
#   git-ignored and never overwritten, and the run's users.
# MODE=host JAR=<jar>: the JVM runs on the host with -Xms1g -Xmx1g -XX:+UseG1GC and every CPU of the machine, as for
#   the published rows; `java` on the PATH must be Java 21. It gets none of the caller's environment.
# MODE=pod IMAGE=<tag>: the JVM runs in the compose file's app container, which has the shape of a Kubernetes pod
#   (2 CPUs, 1 GiB); the compose file's header says how to build the image.
# VUS (500), RATE (unset) and LOGIN (always) are the plateau's; the header of order-flow.js explains them. Without
#   RATE the VUs ramp up for RAMP seconds (20) and stay for PLATEAU seconds (90). With RATE the arrivals start at
#   once, at the full rate, and last RAMP + PLATEAU seconds: the first RAMP seconds are a lead-in that summarize.py
#   leaves out like the ramp, so both kinds of run are read from the same point (the run's own orders are cancelled
#   and refunded 30 s after their payment, and that work belongs to the steady state).
# WARMUP_VUS (100, or 30 with MODE=pod, where 100 would saturate the 2 CPUs) and WARMUP (60, seconds) are the
#   warm-up's, which is always the default closed loop with a login in every iteration, on users of its own.
# WEB_VIRTUAL_THREADS_ENABLED (true) is handed to the application: false puts its requests back on Tomcat's 200
#   platform threads, the other side of the published A/B.
# PASSWORD_HASH_THREADS (0, one per CPU) caps BCrypt concurrency while keeping the queue capacity constant.
# CART_CONFIRM=guarded covers cart edits and checkout. Use versioned (summary default) or legacy (full default) for older runs.
# ADMISSION_ENABLED=true enables the feedback controller for password hashing and checkout.
# JFR=true (host only) records thread CPU load every second during k6, including setup and ramp.
# INBOX_P95_MAX_MS=<positive integer> turns measurement into acceptance: warm-up and k6 must pass, no dropped
#   arrivals, at least one paid order, all paid orders in the merchant inbox, and p95 within the limit.
#
# It starts and removes nothing outside its compose project, deletes no file, and does not start while the project has
# containers. It needs docker compose, k6 and curl. It exits with k6's status when the measured k6 run failed (99, a
# crossed threshold, still counts as measured). Stop it with Ctrl-C: a TERM only takes effect when the running k6 ends.
set -u
# The label's [a-z] must not match capitals, as it does in some locales.
export LC_ALL=C
HERE=$(cd "$(dirname "$0")" && pwd)
BASE=http://localhost:18080

die() { echo "run.sh: $*" >&2; exit 1; }
# --profile pod on every call: without it, down leaves the app container behind.
dc() { docker compose -p onlineorder-order-bench -f "$HERE/compose.yml" --profile pod "$@"; }

L=${1:-}
VUS=${VUS:-500} RATE=${RATE:-} LOGIN=${LOGIN:-always} VT=${WEB_VIRTUAL_THREADS_ENABLED:-true}
HASH_THREADS=${PASSWORD_HASH_THREADS:-0} JFR=${JFR:-false} CATALOG=${CATALOG:-summary}
case $CATALOG in
  summary) CART_CONFIRM=${CART_CONFIRM:-versioned} ;;
  full) CART_CONFIRM=${CART_CONFIRM:-legacy} ;;
  *) die "CATALOG must be summary or full" ;;
esac
case $CART_CONFIRM in guarded | versioned | legacy) ;; *) die "CART_CONFIRM must be guarded, versioned or legacy" ;; esac
ADMISSION_ENABLED=${ADMISSION_ENABLED:-false}
case $ADMISSION_ENABLED in true | false) ;; *) die "ADMISSION_ENABLED must be true or false" ;; esac
export ADMISSION_ENABLED
export CATALOG CART_CONFIRM
case $HASH_THREADS in 0) ;; 0* | *[!0-9]*) die "PASSWORD_HASH_THREADS must be 0 or a positive integer" ;; esac
case $JFR in
  true) [ "${MODE:-}" = host ] && command -v jcmd >/dev/null || die "JFR=true requires MODE=host and jcmd" ;;
  false) ;;
  *) die "JFR must be true or false" ;;
esac
if [ -n "${INBOX_P95_MAX_MS:-}" ]; then
  command -v python3 >/dev/null || die "inbox acceptance needs python3"
fi
WARMUP=${WARMUP:-60} RAMP=${RAMP:-20} PLATEAU=${PLATEAU:-90}
# A label is also part of the users' email addresses and a directory name: no leading dot, no "..".
case $L in '' | .* | *..* | *[!a-z0-9.-]*) die "usage: MODE=host JAR=<jar> | MODE=pod IMAGE=<tag> [VUS= RATE= LOGIN= ...] $0 <label>" ;; esac
case $LOGIN in always | once) ;; *) die "LOGIN must be always or once, got: $LOGIN" ;; esac
case $VT in true | false) ;; *) die "WEB_VIRTUAL_THREADS_ENABLED must be true or false, got: $VT" ;; esac
for tool in docker k6 curl; do command -v "$tool" > /dev/null || die "needs $tool on the PATH"; done
case ${MODE:-} in
  host)
    WARMUP_VUS=${WARMUP_VUS:-100}
    [ -f "${JAR:-}" ] || die "MODE=host needs JAR=<the application's jar>"
    JAR=$(cd "$(dirname "$JAR")" && pwd)/$(basename "$JAR")
    TARGET="$JAR sha256:$(shasum -a 256 "$JAR" 2>/dev/null | cut -c1-64)"
    # The actuator is on the application port, behind the admin login.
    MGMT=$BASE
    ;;
  pod)
    WARMUP_VUS=${WARMUP_VUS:-30}
    TARGET="${IMAGE:-} $(docker image inspect -f '{{.Id}}' "${IMAGE:-}" 2>/dev/null)" || die "MODE=pod needs IMAGE=<a local image>"
    # The actuator has its own port, as in a pod (MANAGEMENT_SERVER_PORT in compose.yml), and needs no login.
    MGMT=http://localhost:18081
    ;;
  *) die "MODE must be host or pod" ;;
esac
for n in VUS WARMUP_VUS WARMUP RAMP PLATEAU ${RATE:+RATE} ${INBOX_P95_MAX_MS:+INBOX_P95_MAX_MS}; do
  case ${!n} in '' | 0* | *[!0-9]*) die "$n must be a positive whole number, got: ${!n}" ;; esac
done

O=$HERE/runs/$L
[ -e "$O" ] && die "$O exists: choose another label"
[ -z "$(dc ps -aq 2>/dev/null)" ] || die "compose project onlineorder-order-bench has containers (another run, or one that was killed); remove them with: docker compose -p onlineorder-order-bench -f $HERE/compose.yml --profile pod down -v"
curl -s -o /dev/null -m 2 "$BASE/" && die "something already answers on $BASE"
mkdir -p "$O" || die "cannot create $O"
printf '%s\n' "label=$L" "mode=$MODE" "target=$TARGET" "vus=$VUS" "rate=$RATE" "login=$LOGIN" "virtual_threads=$VT" \
  "hash_threads=$HASH_THREADS" "admission=$ADMISSION_ENABLED" "jfr=$JFR" "catalog=$CATALOG" "cart_confirm=$CART_CONFIRM" "inbox_p95_max_ms=${INBOX_P95_MAX_MS:-}" \
  "warmup_vus=$WARMUP_VUS" "warmup_s=$WARMUP" "ramp_s=$RAMP" "plateau_s=$PLATEAU" > "$O/run.txt"

APP='' SAMPLERS=''
cleanup() {
  [ -n "$SAMPLERS" ] && kill $SAMPLERS 2>/dev/null
  if [ -n "$APP" ]; then
    kill "$APP" 2>/dev/null
    wait "$APP" 2>/dev/null
  fi
  [ "$MODE" = pod ] && dc logs --no-color --no-log-prefix app > "$O/app.log" 2>&1
  # -v: Redis's and Kafka's images declare anonymous volumes.
  dc down -v --remove-orphans > "$O/compose-down.log" 2>&1
}
trap cleanup EXIT
trap 'exit 130' INT TERM

echo "$L: starting the stack"
if [ "$MODE" = pod ]; then
  APP_IMAGE=$IMAGE WEB_VIRTUAL_THREADS_ENABLED=$VT PASSWORD_HASH_THREADS=$HASH_THREADS dc up -d --wait > "$O/compose.log" 2>&1 || die "compose up failed, see $O/compose.log"
else
  dc up -d --wait db redis kafka > "$O/compose.log" 2>&1 || die "compose up failed, see $O/compose.log"
  # env -i: nothing the caller exported (DATABASE_URL, SPRING_PROFILES_ACTIVE, JAVA_TOOL_OPTIONS) reaches the JVM.
  (cd "$O" && exec env -i PATH="$PATH" SERVER_PORT=18080 DATABASE_URL=jdbc:postgresql://localhost:45433/onlineorder \
    REDIS_HOST=localhost REDIS_PORT=46379 KAFKA_BOOTSTRAP_SERVERS=localhost:49092 \
    FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo SECURITY_RATE_LIMIT_ENABLED=false \
    FULFILMENT_ACCEPT_TIMEOUT=30s CLEANUP_INITIAL_DELAY_MS=900000 WEB_VIRTUAL_THREADS_ENABLED="$VT" PASSWORD_HASH_THREADS="$HASH_THREADS" ADMISSION_ENABLED="$ADMISSION_ENABLED" \
    java -Xms1g -Xmx1g -XX:+UseG1GC -jar "$JAR" > app.log 2>&1) &
  APP=$!
fi

ready=''
for _ in $(seq 1 180); do
  [ "$(curl -s -o /dev/null -m 2 -w '%{http_code}' "$MGMT/actuator/health/readiness")" = 200 ] && ready=1 && break
  if [ -n "$APP" ]; then kill -0 "$APP" 2>/dev/null || break; else [ -n "$(dc ps -q --status running app)" ] || break; fi
  sleep 1
done
[ -n "$ready" ] || die "the application did not get ready, see $O/app.log"
curl -s -o /dev/null -c "$O/admin.cookies" -d 'username=demo@example.com&password=demo123' "$BASE/login"
code=$(curl -s -o /dev/null -w '%{http_code}' -b "$O/admin.cookies" "$MGMT/actuator/prometheus")
[ "$code" = 200 ] || die "$MGMT/actuator/prometheus answered $code"

echo "$L: warm-up, $WARMUP_VUS VUs for $WARMUP s"
# k6 hands its environment to the script, so the warm-up names the two switches it must not inherit.
BASE_URL=$BASE MANAGEMENT_URL=$MGMT VUS=$WARMUP_VUS USER_COUNT=$WARMUP_VUS DURATION=${WARMUP}s USER_PREFIX=w-$L \
  LOGIN=always RATE='' K6_SETUP_TIMEOUT=10m \
  k6 run --quiet --no-usage-report "$HERE/../order-flow.js" > "$O/warm.k6.log" 2>&1
echo "warmup_k6_exit=$?" >> "$O/run.txt"

METRICS='^(onlineorder_admission_[a-z_]+|onlineorder_password_hash_[a-z_]+|onlineorder_fulfilment_merchant_[a-z_]+|onlineorder_outbox_oldest_pending_age_seconds|kafka_consumer_fetch_manager_records_lag_max|jvm_info|system_cpu_count|system_cpu_usage|process_cpu_(usage|time_ns_total)|jvm_threads_(live|peak|daemon)_threads|jvm_memory_used_bytes|jvm_gc_pause_seconds_(count|sum)|hikaricp_connections_(pending|active|timeout_total)|hikaricp_connections_acquire_seconds_(bucket|count|sum)|http_server_requests_seconds_(count|sum)|tomcat_threads_(busy|current)_threads)[{ ]'
(while :; do
  t=$(date +%s)
  # Only a whole scrape is kept: summarize.py would read a metric missing from one cut off at 2 s as 0.
  s=$(curl -s -m 2 -b "$O/admin.cookies" "$MGMT/actuator/prometheus") &&
    echo "$s" | grep -E "$METRICS" | sed "s/^/$t /" >> "$O/prom.txt"
  sleep 1
done) &
SAMPLERS=$!
CONTAINERS=$(dc ps -q)
(while :; do
  docker stats --no-stream --format "$(date +%s) {{.Name}} {{.CPUPerc}} {{.MemUsage}}" $CONTAINERS >> "$O/docker.txt" 2>/dev/null
  sleep 1
done) &
SAMPLERS="$SAMPLERS $!"

if [ "$JFR" = true ]; then
  jcmd "$APP" JFR.start name=orders settings=profile 'jdk.ThreadCPULoad#period=1s' > "$O/jfr.log" 2>&1 || die "cannot start JFR"
fi
if [ -n "$RATE" ]; then
  echo "$L: $RATE iterations/s on up to $VUS VUs for $PLATEAU s after a $RAMP s lead-in, login $LOGIN"
  SHAPE='' DURATION=$((RAMP + PLATEAU))s
else
  echo "$L: $VUS VUs for $PLATEAU s after a $RAMP s ramp, login $LOGIN"
  # The stages replace the script's duration.
  SHAPE="--vus 1 --stage ${RAMP}s:$VUS --stage ${PLATEAU}s:$VUS" DURATION=${PLATEAU}s
fi
BASE_URL=$BASE MANAGEMENT_URL=$MGMT VUS=$VUS USER_COUNT=$VUS DURATION=$DURATION USER_PREFIX=m-$L \
  LOGIN=$LOGIN RATE=$RATE K6_SETUP_TIMEOUT=10m \
  k6 run --quiet --no-usage-report $SHAPE --out "json=$O/k6.json.gz" "$HERE/../order-flow.js" > "$O/k6.log" 2>&1
K6_EXIT=$?
echo "k6_exit=$K6_EXIT" >> "$O/run.txt"
kill $SAMPLERS 2>/dev/null
wait $SAMPLERS 2>/dev/null
SAMPLERS=''
if [ "$JFR" = true ]; then
  jcmd "$APP" JFR.stop name=orders "filename=$O/threads.jfr" >> "$O/jfr.log" 2>&1 || die "cannot stop JFR"
  [ -s "$O/threads.jfr" ] || die "missing JFR recording"
fi

# Payment to merchant inbox row, over the run's paid orders, once the consumers have caught up (at most 60 s):
# paid orders, those in the inbox, the delay's p95 and max in seconds.
Q="SELECT count(*), count(m.order_id),
  round(percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM m.created_at - p.captured_at)::float8)::numeric, 6),
  round(max(extract(epoch FROM m.created_at - p.captured_at))::numeric, 6)
  FROM order_payments p JOIN orders o ON o.id = p.order_id JOIN customers c ON c.id = o.customer_id
  LEFT JOIN merchant_orders m ON m.order_id = p.order_id AND m.paid_at IS NOT NULL WHERE c.email LIKE 'm-$L-%'"
for _ in $(seq 1 12); do
  row=$(dc exec -T db psql -U postgres -d onlineorder -At -F ' ' -c "$Q" 2>&1 | tr '\n' ' ')
  read -r paid in_inbox _ <<< "$row"
  [ -n "$paid" ] && [ "$paid" = "$in_inbox" ] && break
  sleep 5
done
echo "inbox=$row" >> "$O/run.txt"

if [ -n "${INBOX_P95_MAX_MS:-}" ]; then
  python3 "$HERE/accept.py" "$O" || die "acceptance failed, see $O/run.txt"
fi
echo "$L: done (k6 exit $K6_EXIT), stopping; then: python3 $HERE/summarize.py $O"
[ "$K6_EXIT" = 0 ] || [ "$K6_EXIT" = 99 ] || exit "$K6_EXIT"
