"""HTTP probes for recovery of real application effects, independent of component readiness."""
from concurrent.futures import ThreadPoolExecutor
from http.cookiejar import CookieJar
import json
import time
from urllib.error import HTTPError
from urllib.parse import urlencode
from urllib.request import build_opener, HTTPCookieProcessor, ProxyHandler, Request
from uuid import uuid4

from lab import check, wait_for, fetch, kafka, sentinel


class Customer:
    def __init__(self, url, admin=False):
        self.url = url
        self.client = build_opener(ProxyHandler({}), HTTPCookieProcessor(CookieJar()))
        self.email = 'demo@example.com' if admin else 'drill-' + uuid4().hex[:12] + '@example.test'
        password = 'demo123' if admin else 'Resilience123!'
        if not admin:
            self.request('/signup', body=dict(email=self.email, password=password, first_name='Lab', last_name='User'))
        self.request('/login', form=dict(username=self.email, password=password))

    def request(self, path, body=None, form=None, key=None, method=None, base=None):
        headers = {}
        data = None
        if form is not None:
            data = urlencode(form).encode()
        elif body is not None:
            data = json.dumps(body).encode()
            headers['Content-Type'] = 'application/json'
        if key:
            headers['Idempotency-Key'] = key
        with self.client.open(Request((base or self.url) + path, data=data, headers=headers,
                                      method=method), timeout=10) as response:
            raw = response.read()
            return json.loads(raw) if raw else None

    def snapshot(self):
        cart = self.request('/cart?latest=true')
        return {'expected_cart_id': cart['cart_id'], 'expected_cart_version': cart['cart_version']}

    def prepare(self):
        self.request('/cart', body=dict(menu_id=1, **self.snapshot()), key=uuid4().hex)
        body = dict(cardholder_name='Lab User', card_number='4242424242424242', cvv='123', expiry='12/39',
                    **self.snapshot())
        return body, uuid4().hex

    def pay(self, replay_at=None):
        body, key = self.prepare()
        paid = self.request('/payments/checkout', body=body, key=key)
        check(paid['status'] == 'PAID', 'Expected captured checkout')
        if replay_at:
            replay = self.request('/payments/checkout', body=body, key=key, base=replay_at)
            check(replay['id'] == paid['id'], 'Cross-node checkout replay changed order')
        return int(paid['id'])

    def cancel(self, order):
        self.request(f'/orders/{order}/cancel', method='POST', key=uuid4().hex)


def merchant_receipt(lab, order):
    def verify():
        effect = lab.sql(f"""
          SELECT (SELECT count(*) FROM order_payments WHERE order_id={order}),
                 (SELECT count(*) FROM merchant_orders WHERE order_id={order} AND paid_at IS NOT NULL),
                 (SELECT count(*) FROM order_notifications WHERE order_id={order} AND event_type='order.paid'),
                 (SELECT count(*) FROM outbox_events WHERE aggregate_id={order}
                     AND event_type='order.paid' AND status='PUBLISHED')
        """)
        check(effect == '1|1|1|1', f'Order {order}: capture, inbox, notification, published: {effect}')
    wait_for(verify, seconds=90)
    return order


def meter(endpoint, name, labels=(), *, required=False):
    lines = fetch(endpoint + '/actuator/prometheus').splitlines()
    samples = [float(line.split()[1]) for line in lines if line.startswith(name + '{')
               and all(label in line.split()[0] for label in labels)]
    check(samples or not required, f'Missing meter {name} at {endpoint}')
    return sum(samples)


def circuit_drill(lab):
    # Run with one application. The demo gateway declines the first submission per key.
    user = Customer(lab.apps[0])
    order = merchant_receipt(lab, user.pay())
    user.cancel(order)
    prefix = 'onlineorder_aftersales_refund_gateway_circuit_'

    def opened():
        check(meter(lab.management[0], prefix + 'open', required=True) == 1, 'Expected refund circuit to trip')

    wait_for(opened, seconds=12)
    started = time.monotonic()
    second = user.pay()
    user.cancel(second)
    query = f"SELECT attempts,status FROM refunds WHERE order_id={second}"
    check(lab.sql(query) == '0|PENDING', 'A paused refund consumed a claim')
    merchant_receipt(lab, second)
    check(meter(lab.management[0], prefix + 'open', required=True) == 1, 'Probe missed the isolation window')

    def reconciled():
        result = lab.sql(f"""
            SELECT count(*),count(DISTINCT l.provider_reference),sum(r.attempts)
            FROM refunds r JOIN simulated_refund_ledger l ON r.gateway_key=l.gateway_key
              AND r.payment_reference=l.payment_reference AND r.order_id=l.order_id
              AND r.amount=l.amount AND r.currency=l.currency AND r.provider_reference=l.provider_reference
            WHERE r.status='SUCCEEDED' AND r.order_id IN ({order},{second})
        """)
        check(result == '2|2|4', 'Waiting for both successful refunds, got ' + result)
        check(meter(lab.management[0], prefix + 'open', required=True) == 0, 'Circuit did not close')

    wait_for(reconciled, seconds=45)
    blocked = int(meter(lab.management[0], prefix + 'blocked_total'))
    check(blocked > 0, 'Expected a blocked poll')
    return dict(blocked_polls=blocked, paid_while_open=True, credits=2,
                recovery_seconds=round(time.monotonic() - started, 3))


def kafka_drill(lab):
    user = Customer(lab.apps[0])

    def during_loss():
        first = merchant_receipt(lab, user.pay())

        def write_with_insufficient_isr():
            def failures():
                return sum(meter(url, 'onlineorder_outbox_publish_total',
                                 ('result="failure"', 'topic="order-events"')) for url in lab.management)
            baseline = failures()
            order = user.pay()

            def pending():
                # Transient releases give the attempt back. Another node can reclaim immediately
                # and clear last_error. Verify the failure signal and the surviving work separately.
                check(failures() > baseline, f'No order-events send failed for order {order}')
                state = lab.sql(f"""SELECT e.status FROM outbox_events e
                    JOIN order_payments p ON p.order_id=e.aggregate_id
                    WHERE e.event_type='order.paid' AND e.aggregate_id={order} AND e.published_at IS NULL
                    AND e.status IN ('PENDING','PROCESSING')""")
                check(state, f'Order {order} lost its unpublished row')
                return state
            state = wait_for(pending, seconds=35)
            check(lab.sql(f'SELECT count(*) FROM merchant_orders WHERE order_id={order}') == '0',
                  'A write was acknowledged below the required ISR')
            return order, state

        def isolated():
            remaining = lab.sql("SELECT count(*) FROM outbox_events WHERE topic='order-events' AND status<>'PUBLISHED'")
            check(remaining == '0', 'Waiting for earlier order events to drain')

        wait_for(isolated)
        order, state = kafka.with_required_isr(lab.dc, write_with_insufficient_isr)
        start = time.monotonic()
        merchant_receipt(lab, order)
        return dict(leader_loss_order=first, recovered_order=order, retained_outbox=state,
                    drain_seconds=round(time.monotonic() - start, 3))

    return kafka.drill(lab.dc, during_failure=during_loss)


def group_ready(lab, count):
    def assigned():
        snap = kafka.group_snapshot(lab.dc)
        check(snap['stable'] and snap['members'] == count * 3
              and snap['assigned'] == snap['partitions'] == lab.partitions
              and snap['lag'] == 0, f'Unsettled consumer group: {snap}')
        return snap
    return wait_for(assigned, seconds=95, interval=1)


def rebalance(lab):
    size = len(lab.apps)
    check(size >= 3, 'Rebalance needs two surviving nodes for cross-node replay')
    before = group_ready(lab, size)
    owners = [p['owner'] for p in before['positions']]
    check(owners and all(1 <= node <= size for node in owners), f'Unresolved assignment: {before}')
    victim = max(owners, key=owners.count)
    lost = {p['partition']: p['end'] for p in before['positions'] if p['owner'] == victim}
    survivors = [node for node in range(1, size + 1) if node != victim]
    user = Customer(lab.apps[victim - 1])
    name = f'app{victim}'
    user.url = lab.apps[survivors[0] - 1]
    replay_url = lab.apps[survivors[1] - 1]
    start = time.monotonic()
    orders = []
    try:
        lab.dc('kill', '-s', 'SIGKILL', name)
        # A payment can land on an unaffected partition. Keep sending small batches until
        # a surviving owner commits beyond a lost partition's pre-failure log end.
        for batch in range(5):
            new = [user.pay(replay_at=replay_url) for _ in range(6)]
            orders.extend(new)
            if batch == 0:
                observed = wait_for(lambda: kafka.group_snapshot(lab.dc), seconds=30)
            for order in new:
                merchant_receipt(lab, order)
            during = group_ready(lab, size - 1)
            transferred = {p['partition']: p for p in during['positions'] if p['partition'] in lost}
            check(transferred.keys() == lost.keys() and all(p['owner'] in survivors for p in transferred.values()),
                  f'No confirmed successor for every lost partition: {during}')
            advanced = [i for i, p in transferred.items() if p['committed'] is not None and p['committed'] > lost[i]]
            if advanced:
                break
        else:
            raise RuntimeError(f'No new commit on transferred partitions {list(lost)} after {len(orders)} orders')
        elapsed = time.monotonic() - start
    finally:
        lab.dc('start', name)
        lab.apps[victim - 1], lab.management[victim - 1] = lab.wait_app(name)
    after = group_ready(lab, size)
    check(len(set(orders)) == len(orders), 'Each checkout needs its own order')
    merchant_receipt(lab, user.pay(replay_at=lab.apps[victim - 1]))
    return dict(before=before, observed=observed, takeover=during, rejoined=after,
                killed=name, transferred_partitions=sorted(lost), advanced_partitions=sorted(advanced),
                seconds_to_drain=round(elapsed, 3), orders_during_loss=len(orders))


def redis_drill(lab):
    customer = Customer(lab.apps[0])
    admin = Customer(lab.apps[-1], admin=True)
    def menu(url):
        rows = json.loads(fetch(url + '/restaurant/1/menu'))
        return next(row['name'] for row in rows if row['id'] == 1)

    original = menu(lab.apps[0])
    check(all(menu(url) == original for url in lab.apps), 'Initial menu mismatch')
    extra = {}

    def after_promotion():
        start = time.monotonic()
        def session():
            for url in lab.apps:
                check(customer.request('/me', base=url)['email'] == customer.email, 'Lost Redis session')
        wait_for(session, seconds=35)
        extra['session_reconnected_s'] = round(time.monotonic() - start, 3)
        for url in lab.management:
            def connected():
                check(meter(url, 'onlineorder_push_subscribed') == 1, 'Push channel not restored')
            wait_for(connected, seconds=35)
        def cache_counts():
            return [meter(url, 'cache_load_total', ('cache="menu"', 'level="l2"', 'result="success"'))
                    for url in lab.management]
        old = cache_counts()
        name = 'Drill-' + uuid4().hex[:10]
        admin.request('/admin/menu-items/1', body={'name': name}, method='PATCH')
        changed = time.monotonic()
        def fresh():
            with ThreadPoolExecutor(12) as workers:
                names = list(workers.map(menu, lab.apps * 8))
            check(all(value == name for value in names), 'Stale menu after invalidation')
        wait_for(fresh, seconds=15)
        extra['all_caches_fresh_s'] = round(time.monotonic() - changed, 3)
        extra['menu_loads_per_node'] = [int(n - prev) for n, prev in zip(cache_counts(), old)]
        extra['post_promotion_order'] = merchant_receipt(lab, customer.pay(replay_at=lab.apps[-1]))
        admin.request('/admin/menu-items/1', body={'name': original}, method='PATCH')

    result = sentinel.failover(lab.dc, on_promoted=after_promotion)
    return dict(result, **extra)


def quota_drill(lab):
    # Probe one Redis bucket via all applications with the exact same authenticated payment retry.
    user = Customer(lab.apps[0])
    body, key = user.prepare()

    def replay(index):
        return user.request('/payments/checkout', body=body, key=key, base=lab.apps[index % len(lab.apps)])

    start = time.monotonic()
    orders = [int(replay(index)['id']) for index in range(10)]
    check(len(set(orders)) == 1, 'Checkout was not idempotent across nodes')
    try:
        replay(10)
    except HTTPError as error:
        check(error.code == 429 and json.loads(error.read())['code'] == 'RATE_LIMITED',
              'Expected a quota rejection, not a connection or application error')
        retry = int(error.headers['Retry-After'])
        check(1 <= retry <= 6, 'Missing or excessive quota retry hint')
    else:
        raise RuntimeError('The eleventh rapid request escaped the shared limit')
    seconds = round(time.monotonic() - start, 3)
    time.sleep(retry + .05)
    check(replay(11)['id'] == orders[0], 'Refill did not restore the same-key result')
    merchant_receipt(lab, orders[0])
    return dict(allowed=10, denied=1, status=429, retry_seconds=retry, burst_s=seconds,
                recovered=True, orders=len(set(orders)))
