"""Fixed arrival-rate and hot-row loads. Cross-check HTTP success against committed database effects."""
import json
import os
import re
import subprocess

from faults import group_ready, meter
from lab import HERE, check, wait_for


def run_k6(lab, label, script, **settings):
    # Pass destinations, accounts and rate explicitly. Do not pick up the caller's k6 output or target settings.
    env = {k: v for k, v in os.environ.items() if k in ('PATH', 'HOME', 'TMPDIR', 'LANG')}
    targets = ','.join(lab.apps)
    check(all(re.fullmatch(r'http://127\.0\.0\.1:[0-9]+', url) for url in lab.apps), 'Expected loopback')
    env.update(BASE_URL=lab.apps[0], BASE_URLS=targets, MANAGEMENT_URL=lab.management[0], USER_PREFIX=label)
    env.update({k: str(v) for k, v in settings.items()})
    summary = lab.out / (label + '.json')
    with (lab.out / (label + '.log')).open('w') as log:
        subprocess.run(['k6', 'run', '--quiet', '--no-usage-report', '--summary-export', str(summary),
                        str(HERE / script)], cwd=HERE, env=env, stdout=log, stderr=subprocess.STDOUT,
                       check=True, timeout=900 + int(settings.get('DURATION', '0s')[:-1]))
    return json.loads(summary.read_text())['metrics']


def payment_counts(lab):
    return [int(meter(url, 'onlineorder_checkout_requests_total', ('result="success"', 'status="paid"')))
            for url in lab.management]


def validate_load(metrics, expected, per_node):
    check(expected > 0 and per_node and all(n > 0 for n in per_node), 'A node handled no payments')
    check(metrics.get('dropped_iterations', {}).get('count', 0) == 0, 'Dropped arrivals')
    check(metrics['http_req_failed']['value'] == 0 and metrics['checks']['value'] == 1, 'Unexpected HTTP result')
    # k6 can start one extra iteration at the exact closing boundary of a constant-rate window.
    # Only the planned arrival count has that tolerance. HTTP, per-JVM and DB effects must agree exactly.
    actual = metrics['iterations']['count']
    check(actual in (expected, expected + 1), f'Expected {expected} arrivals plus an optional boundary start: {actual}')
    check(actual == metrics['successful_checkouts']['count'] == sum(per_node),
          f'Expected {actual} payments across all nodes, saw {per_node}')
    return int(actual)


def receipts(lab, label, expected):
    check(re.fullmatch('[a-z0-9-]+', label) and expected > 0, 'Invalid measurement cohort')
    # Independent counts prevent duplicate output from offsetting a missing row.
    def query():
        row = lab.sql(f"""
            SELECT count(*), count(DISTINCT o.order_no), count(p.order_id), count(m.order_id), count(n.order_id),
                round((percentile_cont(0.95) WITHIN GROUP
                (ORDER BY extract(epoch FROM m.created_at-p.captured_at)) * 1000)::numeric, 2)
            FROM customers c JOIN orders o ON c.id=o.customer_id
            LEFT JOIN order_payments p ON p.order_id=o.id
            LEFT JOIN merchant_orders m ON m.order_id=o.id AND m.paid_at IS NOT NULL
            LEFT JOIN order_notifications n ON n.order_id=o.id AND n.event_type='order.paid'
            WHERE c.email LIKE '{label}-%@example.test'
        """).split('|')
        check(len(row) == 6 and [int(v) for v in row[:5]] == [expected] * 5,
              f'{label} expected {expected} orders, numbers, payments, receipts and notices. Got {row}')
        delay = float(row[5])
        check(delay >= 0, 'Negative receipt latency')
        return {'paid': expected, 'inbox_p95_ms': delay}
    return wait_for(query, seconds=60)


def fixed_load(lab, args):
    label = 'scale' + str(len(lab.apps))
    group_ready(lab, len(lab.apps))
    before = payment_counts(lab)
    metrics = run_k6(lab, label, '../order-flow.js', USER_COUNT=args.vus, VUS=args.vus,
                     RATE=args.rate, LOGIN=args.login, DURATION=f'{args.duration}s',
                     CATALOG='summary', CART_CONFIRM='guarded', K6_SETUP_TIMEOUT='10m')
    per_node = [n - old for n, old in zip(payment_counts(lab), before)]
    expected = args.rate * args.duration
    actual = validate_load(metrics, expected, per_node)
    result = receipts(lab, label, actual)
    result.update(nodes=len(lab.apps), per_node=per_node, rate=args.rate, duration_s=args.duration,
                  vus=args.vus, login=args.login, checkout_p99_ms=round(metrics['checkout_latency_ms']['p(99)'], 2),
                  settled_group=group_ready(lab, len(lab.apps)))
    lab.record(label, result)
    check(result['inbox_p95_ms'] <= args.inbox_ms, f'{label} exceeded receipt P95 budget {args.inbox_ms}ms')


def stock_load(lab, args):
    label = 'race'
    group_ready(lab, len(lab.apps))
    def refusals():
        return [int(meter(url, 'onlineorder_admission_checkout_rejected_total', required=True))
                for url in lab.management]

    before = refusals()
    try:
        metrics = run_k6(lab, label, 'stock/mixed.js', STOCK=args.stock, BUYERS=args.buyers,
                         NORMAL_BUYERS=args.normal, PREP_MS=args.prep_ms)
    finally:
        # Keep this distinction in a failing run too. A global refusal cannot count as hot-item backoff.
        rejected = [n - old for n, old in zip(refusals(), before)]
        lab.record('stock_admission_rejected_per_node', rejected)
    check(all(n == 0 for n in rejected), f'Global admission rejected stock requests: {rejected}')
    counts = {name: metrics[name]['count'] for name in
              ['stock_paid', 'normal_paid', 'stock_sold_out', 'stock_late_start', 'stock_unexpected', 'stock_busy']}
    check(counts['stock_paid'] == args.stock and counts['normal_paid'] == args.normal
          and counts['stock_sold_out'] == args.buyers - args.stock
          and counts['stock_late_start'] == counts['stock_unexpected'] == 0, f'Wrong result: {counts}')
    result = receipts(lab, label, args.stock + args.normal)
    data = lab.sql("""
        SELECT sum(h.quantity) FILTER (WHERE h.menu_item_id=1 AND h.stock_reserved AND c.email LIKE 'race-hot-%'),
               sum(h.quantity) FILTER (WHERE h.menu_item_id=2 AND NOT h.stock_reserved AND c.email LIKE 'race-normal-%'),
               sum(h.quantity)
        FROM customers c JOIN orders o ON o.customer_id=c.id JOIN order_history_items h ON h.order_id=o.id
        WHERE c.email LIKE 'race-%@example.test' AND o.status='PAID'
    """)
    check(data == f'{args.stock}|{args.normal}|{args.stock + args.normal}', f'Reservation mismatch: {data}')
    result.update(counts, buyers=args.buyers, stock=args.stock, normal=args.normal,
                  hot_p99_ms=round(metrics['stock_checkout_duration']['p(99)'], 2),
                  normal_p99_ms=round(metrics['normal_checkout_duration']['p(99)'], 2))
    lab.record('stock', result)
