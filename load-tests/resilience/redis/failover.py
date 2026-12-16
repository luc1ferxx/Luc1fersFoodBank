"""A bounded failover drill for redis/compose.yml. The caller owns the isolated project."""
import json
import subprocess
import time
import uuid

NODES = ('redis1', 'redis2')
SENTINELS = ('sentinel1', 'sentinel2', 'sentinel3')


def _cli(dc, service, *args):
    port = '26379' if service in SENTINELS else '6379'
    return json.loads(dc('exec', '-T', service, 'redis-cli', '--json', '-p', port, *args, timeout=5))


def _check(condition, message):
    if not condition:
        raise RuntimeError(message)


def _until(check, timeout):
    deadline = time.monotonic() + timeout
    while True:
        try:
            return check()
        except (RuntimeError, subprocess.SubprocessError, json.JSONDecodeError) as exc:
            if time.monotonic() >= deadline:
                raise TimeoutError(f'Redis did not converge: {exc}') from exc
            time.sleep(0.4)


def _consensus(dc, expected, require_replica=False):
    address = dc('exec', '-T', expected, 'hostname', '-i', timeout=5).strip()
    for sentinel in SENTINELS:
        report = _cli(dc, sentinel, 'SENTINEL', 'MASTER', 'foodbank')
        _check(report['ip'] == address and report['port'] == '6379' and report['flags'] == 'master',
               f'{sentinel} sees {report["ip"]} ({report["flags"]}), expected {address}')
        _check(report['num-other-sentinels'] == '2' and report['quorum'] == '2',
               f'{sentinel} has not discovered both peers with quorum 2')
        if require_replica:
            _check(report['num-slaves'] == '1', f'{sentinel} has not identified exactly one replica')


def _ready(dc):
    roles = {name: _cli(dc, name, 'ROLE') for name in NODES}
    primaries = [name for name, role in roles.items() if role[0] == 'master']
    _check(len(primaries) == 1, f'Expected one primary, found {primaries}')
    primary = primaries[0]
    replica = next(name for name in NODES if name != primary)
    _check(len(roles[primary][2]) == 1 and roles[replica][0] == 'slave'
           and roles[replica][3] == 'connected', 'Replication link is not ready')
    _consensus(dc, primary, require_replica=True)
    for sentinel in SENTINELS:
        result = _cli(dc, sentinel, 'SENTINEL', 'CKQUORUM', 'foodbank')
        _check(result.startswith('OK'), f'{sentinel} cannot elect a new primary')
    return primary


def wait_ready(dc, timeout=60):
    """Require connected replication, matching discovery and a working quorum before starting traffic."""
    return _until(lambda: _ready(dc), timeout)


def failover(dc, on_promoted=None, timeout=75):
    """Kill the elected primary, verify the promoted node, run the caller's probe and rejoin the old primary."""
    old = wait_ready(dc, timeout)
    new = next(name for name in NODES if name != old)
    key = f'foodbank:drill:{uuid.uuid4().hex}'
    # WAIT must use the same connection as SET. This acknowledges the test marker only.
    ack = dc('exec', '-T', old, 'sh', '-ec',
             'printf "SET %s before EX 600\\nWAIT 1 3000\\n" "$1" | redis-cli --raw', 'probe', key, timeout=8)
    _check(ack.splitlines() == ['OK', '1'], 'Replica did not acknowledge the marker. No fault injected.')

    def check_promotion():
        _check(_cli(dc, new, 'ROLE')[0] == 'master', f'{new} is still replicating')
        _consensus(dc, new)

    started = time.monotonic()
    try:
        dc('kill', '-s', 'SIGKILL', old, timeout=15)
        _until(check_promotion, timeout)
        _check(_cli(dc, new, 'GET', key) == 'before', 'Promoted primary lost the acknowledged marker')
        _check(_cli(dc, new, 'SET', key, 'after', 'EX', '600') == 'OK', 'Promoted primary rejected a write')
        promoted = time.monotonic()
        if on_promoted is not None:
            on_promoted()
    finally:
        # Also restore the replica if an application assertion fails.
        restarting = time.monotonic()
        dc('start', old, timeout=20)
        recovered = wait_ready(dc, timeout)
    _check(recovered == new, 'Unexpected second promotion while rejoining the failed node')
    _check(_cli(dc, old, 'GET', key) == 'after', 'Rejoined replica did not receive the post-promotion write')
    _cli(dc, new, 'DEL', key)
    return {
        'failed_primary': old,
        'promoted_primary': new,
        'promotion_seconds': round(promoted - started, 3),
        'rejoin_seconds': round(time.monotonic() - restarting, 3),
        'replication_verified': True,
    }
