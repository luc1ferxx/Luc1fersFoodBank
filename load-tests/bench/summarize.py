"""usage: python3 load-tests/bench/summarize.py <run directory>... > summary.tsv

One tab-separated row per run of run.sh, from its run.txt, k6.json.gz, prom.txt and docker.txt.

The rates, the latencies (ms), pending_max, acquire_p99_ms (the upper bound of the Hikari histogram bucket the p99
falls in) and the CPU columns cover the plateau without its first 10 s (or without its first half, when it is shorter
than 20 s); the plateau starts after the ramp, or after the lead-in of a RATE run. WIN_FROM and WIN_TO move that
window: seconds after the run's first request that is not setup's. A directory without k6.json.gz (a run that never
started) is named on stderr and left out.
errors (answers that are not 2xx or 3xx, by status) and dropped (iterations k6 could not start: RATE with every VU
busy) cover the whole k6 run after its setup, timeouts (Hikari's connection timeouts) the setup too, and inbox_p95_s
every paid order of the run. cpu_cores is the JVM's CPU time per second and cpus what it had; containers_cpu is
docker's figure per container, in cores. login_s shows what a LOGIN=once row still contains of logins.

Python 3.11 or later (k6 writes its timestamps with nanoseconds).
"""
import gzip
import json
import math
import os
import re
import statistics
import sys
from collections import Counter, defaultdict
from datetime import datetime

PROM = re.compile(r'^(\d+) (\w+)(\{.*\})? (\S+)$')
NAN = float('nan')


def pct(xs, p):
    if not xs:
        return NAN
    xs = sorted(xs)
    k = (len(xs) - 1) * p / 100
    f = int(k)
    c = min(f + 1, len(xs) - 1)
    return xs[f] + (xs[c] - xs[f]) * (k - f)


assert pct([40, 10, 30, 20], 50) == 25 and pct([7], 99) == 7


def k6_stats(path, run):
    points = []  # (epoch s, duration ms, name, status, error_code)
    dropped = 0
    with gzip.open(path, 'rt') as fh:
        for line in fh:
            if '"type":"Point"' not in line:
                continue
            if '"metric":"dropped_iterations"' in line:
                dropped += json.loads(line)['data']['value']
            if '"metric":"http_req_duration"' not in line:
                continue
            d = json.loads(line)['data']
            tags = d['tags']
            if tags.get('group') == '::setup':
                continue
            points.append((datetime.fromisoformat(d['time']).timestamp(), d['value'], tags.get('name', ''),
                           tags.get('status', ''), tags.get('error_code', '')))
    if not points:
        sys.exit(f'{path}: no request after setup')
    ramp, plateau = float(run['ramp_s']), float(run['plateau_s'])
    t0 = min(p[0] for p in points)
    lo = t0 + float(os.environ.get('WIN_FROM', ramp + min(10, plateau / 2)))
    hi = t0 + float(os.environ.get('WIN_TO', ramp + plateau))
    win = [p for p in points if lo <= p[0] < hi]
    secs = hi - lo
    by_name = defaultdict(list)
    for p in win:
        by_name[p[2]].append(p[1])
    menus = by_name['GET /restaurants/menu'] + by_name['GET /restaurant/{id}/menu']
    # Status 0 is no answer at all; k6's error code then says why (1050 a timeout, 1212 a refused connection, ...).
    bad = Counter(p[3] if p[3] != '0' else '0/' + p[4] for p in points if not p[3].startswith(('2', '3')))
    durs = [p[1] for p in win]
    return lo, hi, {
        'req_s': len(win) / secs,
        'checkout_s': sum(1 for p in win if p[2] == 'POST /payments/checkout' and p[3] == '200') / secs,
        'login_s': len(by_name['POST /login']) / secs,
        'p50': pct(durs, 50), 'p95': pct(durs, 95), 'p99': pct(durs, 99),
        'p99_login': pct(by_name['POST /login'], 99), 'p99_menus': pct(menus, 99),
        'p99_cart': pct(by_name['POST /cart'], 99), 'p99_checkout': pct(by_name['POST /payments/checkout'], 99),
        'p99_orders': pct(by_name['GET /orders'], 99),
        'errors': ' '.join(f'{k}:{v}' for k, v in sorted(bad.items())) or '0',
        'dropped': int(dropped),
    }


def prom_stats(path, lo, hi):
    samples = defaultdict(lambda: defaultdict(float))  # t -> metric -> value, summed over its label sets
    buckets = defaultdict(dict)  # t -> le -> cumulative count of connection acquisitions
    with open(path) as fh:
        for line in fh:
            m = PROM.match(line.strip())
            if not m:
                continue
            t, name, labels, value = int(m[1]), m[2], m[3] or '', float(m[4])
            if name == 'hikaricp_connections_acquire_seconds_bucket':
                le = float(re.search(r'le="([^"]+)"', labels)[1])
                buckets[t][le] = buckets[t].get(le, 0) + value
            else:
                samples[t][name] += value
    ts = sorted(t for t in samples if lo <= t < hi)
    if len(ts) < 2:
        return {}
    first, last = samples[ts[0]], samples[ts[-1]]
    out = {
        'pending_max': int(max(samples[t]['hikaricp_connections_pending'] for t in ts)),
        'timeouts': int(samples[max(samples)]['hikaricp_connections_timeout_total']
                        - samples[min(samples)]['hikaricp_connections_timeout_total']),
        'cpus': int(last['system_cpu_count']),
        'cpu_cores': (last['process_cpu_time_ns_total'] - first['process_cpu_time_ns_total']) / 1e9 / (ts[-1] - ts[0]),
    }
    b0, b1 = buckets.get(ts[0], {}), buckets.get(ts[-1], {})
    delta = {le: b1[le] - b0.get(le, 0) for le in b1}
    total = delta.get(math.inf, 0)
    if total:
        out['acquire_p99_ms'] = min(le for le, c in delta.items() if c >= 0.99 * total) * 1000
    return out


def docker_stats(path, lo, hi):
    per_container = defaultdict(list)
    with open(path) as fh:
        for line in fh:
            f = line.split()
            if len(f) >= 3 and f[2].endswith('%') and lo <= int(f[0]) < hi:
                # onlineorder-order-bench-db-1 -> db
                per_container[f[1].rsplit('-', 2)[-2]].append(float(f[2][:-1]) / 100)
    return {'containers_cpu': ' '.join(f'{k}:{statistics.fmean(v):.2f}' for k, v in sorted(per_container.items())) or '-'}


COLUMNS = ['run', 'mode', 'vthreads', 'vus', 'rate', 'login', 'req_s', 'checkout_s', 'login_s', 'p50', 'p95', 'p99', 'p99_login',
           'p99_menus', 'p99_cart', 'p99_checkout', 'p99_orders', 'errors', 'dropped', 'pending_max', 'acquire_p99_ms',
           'timeouts', 'cpus', 'cpu_cores', 'containers_cpu', 'inbox_p95_s']


def cell(value):
    if isinstance(value, float):
        return '-' if math.isnan(value) else f'{value:.1f}'
    return str(value)


print('\t'.join(COLUMNS))
for d in sys.argv[1:]:
    d = d.rstrip('/')
    if not os.path.exists(f'{d}/k6.json.gz'):
        print(f'{d}: no k6.json.gz, left out', file=sys.stderr)
        continue
    with open(f'{d}/run.txt') as fh:
        run = dict(line.rstrip('\n').split('=', 1) for line in fh if '=' in line)
    lo, hi, row = k6_stats(f'{d}/k6.json.gz', run)
    for stats, part in ((prom_stats, 'prom.txt'), (docker_stats, 'docker.txt')):
        if os.path.exists(f'{d}/{part}'):
            row.update(stats(f'{d}/{part}', lo, hi))
    # run.sh writes: paid orders, those that reached the inbox within 60 s, their delay's p95 and its max.
    inbox = run.get('inbox', '').split()
    if len(inbox) == 4:
        row['inbox_p95_s'] = inbox[2] if inbox[0] == inbox[1] else f'{inbox[2]} ({inbox[1]} of {inbox[0]} arrived)'
    row.update(run=run['label'], mode=run['mode'], vthreads=run.get('virtual_threads', '-'), vus=run['vus'],
               rate=run['rate'] or '-', login=run['login'])
    print('\t'.join(cell(row.get(c, '-')) for c in COLUMNS))
