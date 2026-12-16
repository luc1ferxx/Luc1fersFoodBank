"""Check a measured run independently: python3 accept.py RUN_DIRECTORY [MAX_P95_MS]."""
import gzip
import json
import sys
from decimal import Decimal, InvalidOperation
from pathlib import Path


def check(run, drops, limit_ms):
    if limit_ms <= 0:
        raise ValueError("inbox p95 budget must be positive")
    for key in ('warmup_k6_exit', 'k6_exit'):
        if run.get(key) != '0':
            raise ValueError(f"{key}={run.get(key)}")
    if drops:
        raise ValueError(f"{drops} arrivals could not start")
    parts = run.get('inbox', '').split()
    if len(parts) != 4:
        raise ValueError("missing or incomplete inbox measurement")
    paid, received = map(int, parts[:2])
    if paid <= 0 or received != paid:
        raise ValueError(f"merchant inbox received {received} of {paid} paid orders")
    p95, peak = (Decimal(s) * 1000 for s in parts[2:])
    if not p95.is_finite() or not peak.is_finite() or p95 < 0 or peak < p95:
        raise ValueError("invalid inbox delays")
    if p95 > limit_ms:
        raise ValueError(f"merchant inbox p95 {p95} ms exceeds {limit_ms} ms")
    return f"{received}/{paid} orders reached the merchant inbox, p95 {p95} ms <= {limit_ms} ms"


def dropped_arrivals(path):
    drops = 0
    checkout_seen = False
    with gzip.open(path, 'rt') as stream:
        for line in stream:
            if 'dropped_iterations' not in line and (checkout_seen or 'http_req_duration' not in line):
                continue
            point = json.loads(line)
            if point['type'] != 'Point':
                continue
            if point['metric'] == 'dropped_iterations':
                drops += int(point['data']['value'])
            elif point['metric'] == 'http_req_duration':
                tags = point['data']['tags']
                checkout_seen = tags.get('name') == 'POST /payments/checkout' and tags.get('status') == '200'
    if not checkout_seen:
        raise ValueError("no successful checkout in k6 observations")
    return drops


if __name__ == '__main__':
    if len(sys.argv) not in (2, 3):
        sys.exit(__doc__)
    directory = Path(sys.argv[1])
    try:
        run = dict(line.split('=', 1) for line in (directory / 'run.txt').read_text().splitlines() if '=' in line)
        budget = int(sys.argv[2] if len(sys.argv) == 3 else run['inbox_p95_max_ms'])
        print(check(run, dropped_arrivals(directory / 'k6.json.gz'), budget))
    except (InvalidOperation, KeyError, ValueError, OSError, EOFError) as exc:
        sys.exit(f"{directory}: acceptance failed: {exc}")
