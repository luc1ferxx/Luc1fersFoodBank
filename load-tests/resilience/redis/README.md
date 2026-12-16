# Redis Sentinel and catalog loads

This disposable Compose fragment runs two Redis 7.4 data nodes and three Sentinels on the lab's
private network. The initial primary is `redis1`. Two Sentinels form a quorum. There are no host ports,
credentials or persistent named volumes. The short 3-second failure detector is for the lab.
Use a fresh project for each run. A node restarted after an election consults at least two Sentinels
before serving again. The lab exercises one failed data node while the Sentinels remain available.

## Application configuration

Activate `SPRING_PROFILES_ACTIVE=sentinel` to use
[application-sentinel.yml](../../../backend/src/main/resources/application-sentinel.yml).
The default profile continues to use the single Redis endpoint. The optional profile reads
`REDIS_SENTINEL_MASTER` (default `foodbank`) and `REDIS_SENTINEL_NODES` (default
`sentinel1:26379,sentinel2:26379,sentinel3:26379`). The application must be able to reach both
the Sentinels and the data addresses they report. The lab runs the applications on the same network.

Spring Session, the rate limiter, catalog L2 and both Pub/Sub listeners use Boot's connection factory.
A newly subscribed cache listener clears all local entries to remove any values whose invalidations
it missed. A Redis failure can still interrupt sessions and push signals. Redis replication is
asynchronous. An acknowledged test marker and a surviving session do not imply zero loss for other
writes. A stale L2 entry can still survive a lost invalidation until its TTL expires.

## Exercise and evidence

The full lab calls `redis_drill` in [faults.py](../faults.py). It warms the catalog before the outage.
Once a new primary is writable, the callback checks the existing session across application instances,
waits for subscriptions to recover, changes a menu item, checks the other instances for the new value
and exercises checkout. The old node remains stopped during that callback.

The following smaller check needs Python 3.11+ and Docker Compose only. Run it from the repository root.

```sh
cd load-tests/resilience
python3 -B -m unittest redis.test_failover
python3 -B - <<'PY'
import subprocess, uuid
from redis.failover import failover

project = 'redis-drill-' + uuid.uuid4().hex[:16]
def dc(*args, timeout=90):
    return subprocess.run(['docker', 'compose', '-p', project, '-f', 'redis/compose.yml', *args],
                          check=True, text=True, stdout=subprocess.PIPE, timeout=timeout).stdout

try:
    dc('up', '-d', '--wait')
    for _ in range(2):
        print(failover(dc))
finally:
    dc('down', '-v')
PY
```

Before stopping the current primary with SIGKILL, the check verifies replication and Sentinel consensus.
It writes a marker and waits for one replica acknowledgment on the same connection. The new primary
must retain the marker and accept a second write. After restart, the old primary must become a connected
replica containing the second write. A failed application assertion still triggers restart and recovery.

One local run on 2026-12-12 with the private Redis stack only produced the following results.
Promotion includes Docker commands, polling, agreement across all three Sentinels and the marker checks.
Rejoin includes the old node's startup, a replication check and marker cleanup.

| Primary change | Promotion | Rejoin |
| --- | ---: | ---: |
| redis1 → redis2 | 5.112 s | 1.916 s |
| redis2 → redis1 | 5.136 s | 0.799 s |

## Observe requests sharing a load

Group these meters by instance and catalog cache. They never label a user, restaurant or menu item.

| Prometheus metric | Meaning |
| --- | --- |
| `onlineorder_cache_coalesced_total` | Calls that found an unfinished load for the same key. A completed L1 hit does not increment it. |
| `onlineorder_cache_waiters` | Calls joining those loads now. A short burst can fall entirely between two scrapes. |
| `cache_load_total{level="l2",result="success"}` | Successful source loads after both cache levels missed or Redis was unavailable. |
| `onlineorder_cache_invalidations_received_total` | L1 invalidations from another instance. |

A local burst of 36 menu reads with 24 client threads against one fresh H2 application using the
Sentinel profile observed one menu source load, 22 callers joining it and zero remaining waiters.
Scheduling affects the split between joiners and completed hits. Each JVM coalesces its own requests.
The deterministic `TwoLevelCacheTests` hold a loader in flight, verify 31 waiters and check that
failed loads also release every waiter.
