#!/usr/bin/env python3
"""Run the FoodBank resilience lab on a fresh Docker Compose project."""
import argparse
import re
import signal
import sys
from pathlib import Path

from faults import circuit_drill, kafka_drill, rebalance, redis_drill, group_ready, quota_drill
from lab import Lab, DEFAULT_JAR, HERE, check, wait_for
from traffic import fixed_load, stock_load


STAGES = ('circuit', 'scale', 'stock', 'redis', 'kafka', 'rebalance', 'quota')


def options(argv):
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument('label', help='fresh run directory name under runs/')
    p.add_argument('--jar', type=Path, default=DEFAULT_JAR)
    p.add_argument('--only', nargs='+', choices=STAGES, default=STAGES, help='subset, in lab order')
    p.add_argument('--partitions', type=int, choices=(3, 6), default=3)
    p.add_argument('--pool', type=int, default=30, help='total application DB connection budget')
    p.add_argument('--checkout-wait-ms', type=int, default=250, help='global admission wait before checkout')
    p.add_argument('--rate', type=int, default=12, help='total iteration starts per second')
    p.add_argument('--duration', type=int, default=20, help='arrival window in seconds at each scale')
    p.add_argument('--login', choices=('once', 'always'), default='once')
    p.add_argument('--vus', type=int, default=60)
    p.add_argument('--inbox-ms', type=int, default=2000)
    p.add_argument('--buyers', type=int, default=80)
    p.add_argument('--stock', type=int, default=20)
    p.add_argument('--normal', type=int, default=20)
    p.add_argument('--hot-limit', type=int, default=2, help='per JVM hot item concurrency, 0 for baseline')
    p.add_argument('--prep-ms', type=int, default=15000)
    args = p.parse_args(argv)
    if not re.fullmatch('[a-z0-9][a-z0-9-]{0,48}', args.label):
        p.error('Use a fresh lowercase name with letters, digits and hyphens')
    if args.pool % 6 or not 6 <= args.pool <= 90:
        p.error('--pool must be divisible by 6 and between 6 and 90')
    if min(args.rate, args.duration, args.vus, args.inbox_ms, args.normal, args.stock, args.prep_ms) < 1:
        p.error('Workload and latency settings must be positive')
    if not 0 <= args.checkout_wait_ms <= 2000:
        p.error('Checkout admission wait must be between 0 and 2000 ms')
    if args.hot_limit < 0 or args.stock >= args.buyers:
        p.error('Require buyers > stock and a nonnegative hot limit')
    if 'scale' in args.only and (args.vus < 3 or args.rate * args.duration < 3):
        p.error('Scale needs at least three VUs and three payments')
    return args


def execute(lab, args):
    if {'scale', 'circuit'}.intersection(args.only):
        lab.scale(1)
    if 'circuit' in args.only:
        lab.record('circuit', circuit_drill(lab))
    if 'scale' in args.only:
        for count in (1, 2, 3):
            if count != 1:
                lab.scale(count)
            fixed_load(lab, args)
    if {'redis', 'stock', 'rebalance', 'kafka'}.intersection(args.only) and len(lab.apps) != 3:
        lab.scale(3)
    if 'stock' in args.only:
        stock_load(lab, args)
    for name, exercise in [('redis', redis_drill), ('kafka', kafka_drill), ('rebalance', rebalance)]:
        if name in args.only:
            print(f'Running {name} exercise', flush=True)
            lab.record(name, exercise(lab))
    if 'quota' in args.only:
        lab.env['LAB_QUOTAS'] = 'true'
        lab.scale(3)
        group_ready(lab, len(lab.apps))
        lab.record('quota', quota_drill(lab))
    lab.record('final_group', group_ready(lab, len(lab.apps)))

    def drained():
        result = lab.sql("""
            SELECT (SELECT count(*) FROM outbox_events WHERE status <> 'PUBLISHED'),
                   (SELECT count(*) FROM dead_letter_events),
                   (SELECT count(*) FROM order_payments p WHERE NOT EXISTS (
                      SELECT 1 FROM merchant_orders m WHERE m.order_id=p.order_id AND m.paid_at IS NOT NULL))
        """)
        check(result == '0|0|0', f'Unpublished, dead letters or missing receipts: {result}')

    wait_for(drained)
    lab.record('outstanding', {'unpublished': 0, 'dead_letters': 0, 'missing_receipts': 0})


def interrupted(signum, frame):
    raise KeyboardInterrupt(f'Interrupted by signal {signum}')


def main(argv):
    args = options(argv)
    signal.signal(signal.SIGTERM, interrupted)
    lab = Lab(HERE / 'runs' / args.label, args.jar, args.partitions, args.pool, args.hot_limit,
              args.checkout_wait_ms)
    with lab.running():
        lab.record('requested', list(args.only))
        execute(lab, args)
    lab.record('passed', True)


if __name__ == '__main__':
    main(sys.argv[1:])
