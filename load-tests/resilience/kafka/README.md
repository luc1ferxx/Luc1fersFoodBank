# Kafka failover and committed offsets

The resilience harness owns this Compose fragment. Use a fresh lab project for every drill. The brokers
have no published ports. Only the lab network can reach `kafka1:9092`, `kafka2:9092` and `kafka3:9092`.
Each node is a KRaft voter and a broker. Killing one preserves the controller majority. The broker
configuration disables unclean leader election and automatic topic creation. The application creates
its own topics with three replicas and a minimum in-sync replica count of two.

The host needs a JDK 21 and the application's executable JAR. The harness supplies the JAR path through
`RESILIENCE_JAR`. It compiles `KafkaProbe.java` against the JAR's Kafka client in a temporary directory and
copies the probe and its libraries to the unprivileged `kafka-probe` service. The native broker image
has no Kafka Admin CLI. No dependency download is needed once the JAR and both Docker images are present.

## What the checks prove

1. `wait_ready(dc)` verifies the expected cluster ID and all three registered broker IDs before the
   application starts. It creates no topics. Each disposable node gets a distinct directory UUID when
   first formatted because simultaneous native formatters have generated duplicate IDs in this lab.
   A restarted broker keeps its original log and identity.
2. After application startup, `drill(dc, during_failure)` checks the order topic configuration and creates
   two single-partition control topics with the same replica placement as order partition zero.
   Both must accept a baseline record at offset zero with `acks=all`.
3. The harness sends SIGKILL to the current leader of `order-events` partition zero. It waits until that
   partition has a new leader and every partition of the order and control topics has two in-sync replicas.
   `lab-durable` (minimum two) must acknowledge another record. `lab-strict` (minimum three) must reject
   the write with `NotEnoughReplicasException`. The negative control disables producer retries and
   idempotence to expose the exact response. A timeout or any other error fails the drill.
4. The callback can submit normal orders under the degraded cluster. Inside this callback,
   `with_required_isr(dc, callback)` can also test the application's outbox against unavailable writes.
   It checks the lab controls, the order topic's replica count, current ISR and effective minimum. It
   temporarily raises only the order topic's minimum from two to three. The callback runs after two
   matching configuration reads. A `finally` block restores two and verifies the change even if the
   callback fails. This isolates write refusal from controller quorum loss. Application retries can keep
   a publish in flight until the broker again accepts writes. Verify the outbox and downstream effects
   separately from successful HTTP responses.
5. A separate `finally` block starts the same broker and waits for ISR three on the order and control topics.
   The strict control must accept a record at offset one. A reader with explicit partition assignments,
   outside the application consumer groups, checks the exact content and end offset of both control logs.
   The resulting four records exclude the rejected write. Both timing fields include process startup,
   Docker calls and metadata polling. They are observed upper bounds for this run.

`group_snapshot(dc, group, topic)` reads committed offsets and membership from the broker even when no
consumer process reports metrics. `members` counts the entire group. `assigned` counts its assigned
partitions for the selected topic. `lag` sums each partition's log end minus its committed next offset.
For a missing commit the probe starts at the earliest retained offset and increments `uncommitted`.
An existing commit outside the retained log fails the observation. A lag of zero can coexist with a
stopped group or empty partitions. Compare membership, assignment and lag, then reconcile business rows.
Snapshots span multiple broker calls and can see a rebalance in progress.

Each position includes its partition number, end offset, committed next offset (null if absent), and
owner number. The probe matches the group member's socket address to the Compose application's DNS
entry. Owner zero means unassigned or unresolved. The rebalance exercise selects a node that actually
owns partitions. It kills that node, submits orders on one survivor and retries the same keys on a
different survivor. The group must reach STABLE, reassign all of the lost partitions to survivors, drain
lag, and commit beyond a lost partition's pre-failure end. It sends up to five batches of six orders
because real keys can map to unaffected partitions. Every payment is reconciled against its receipt,
notification and outbox event. The final check starts the original instance and retries an order there.

The lab assumes disposable storage on one Docker host. Leader changes and acknowledged record checks
do not establish resilience to a host failure, correlated disk loss or end-to-end exactly-once delivery.

## Orchestration tests

From the repository root run

```sh
python3 -B -m unittest discover -s load-tests/resilience -p 'test_probe.py'
```

The tests cover membership without consumers, leader selection, retrying transitional metadata,
and recovery on both workload and configuration failures. Use the full resilience harness to exercise
actual brokers and application traffic.
