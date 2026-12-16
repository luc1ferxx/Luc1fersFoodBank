// One guarded checkout per customer on an isolated demo stack. See README.md before running.
// PREP_MS covers logins and cart setup. Both groups start checkout against the same deadline.
import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

function positive(name, fallback) {
  const value = Number(__ENV[name] || fallback);
  if (!Number.isSafeInteger(value) || value <= 0) throw new Error(name + ' must be a positive integer');
  return value;
}

const targets = (__ENV.BASE_URLS || __ENV.BASE_URL || '').split(',').map(url => url.trim().replace(/\/$/, ''));
if (targets.some(url => !/^http:\/\/(127\.0\.0\.1|localhost):\d{1,5}$/.test(url))) {
  throw new Error('Set BASE_URL or BASE_URLS to isolated local app ports');
}
const stock = positive('STOCK', 20);
const hot = positive('BUYERS', 80);
const normal = positive('NORMAL_BUYERS', 20);
const hotId = positive('ITEM_ID', 1);
const normalId = positive('NORMAL_ITEM_ID', 2);
const prep = positive('PREP_MS', 15000);
const retries = positive('MAX_BUSY_RETRIES', 12);
if (hot <= stock || hotId === normalId) throw new Error('Require BUYERS > STOCK and distinct items');
const password = __ENV.USER_PASSWORD || 'LoadTest123!';
const admin = __ENV.ADMIN_EMAIL || 'demo@example.com';
const adminPassword = __ENV.ADMIN_PASSWORD || 'demo123';
const stockUrl = id => targets[0] + '/admin/menu-items/' + id + '/stock';

export const options = {
  maxRedirects: 0,
  setupTimeout: '10m',
  scenarios: {
    mixed: {
      executor: 'per-vu-iterations', vus: hot + normal, iterations: 1,
      maxDuration: Math.ceil(prep / 1000 + 60 + retries * 2) + 's',
    },
  },
  summaryTrendStats: ['count', 'min', 'med', 'avg', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    iterations: ['count==' + (hot + normal)],
    stock_paid: ['count==' + stock],
    stock_sold_out: ['count==' + (hot - stock)],
    normal_paid: ['count==' + normal],
    stock_unexpected: ['count==0'],
    stock_late_start: ['count==0'],
    http_req_failed: ['rate==0'],
    checks: ['rate==1'],
    ...(__ENV.NORMAL_P99_MS ? { normal_checkout_duration: ['p(99)<=' + positive('NORMAL_P99_MS')] } : {}),
  },
};

const paid = new Counter('stock_paid');
const out = new Counter('stock_sold_out');
const others = new Counter('normal_paid');
const busy = new Counter('stock_busy');
const failed = new Counter('stock_unexpected');
const late = new Counter('stock_late_start');
const hotLatency = new Trend('stock_checkout_duration', true);
const normalLatency = new Trend('normal_checkout_duration', true);

function json(key) {
  const headers = { 'Content-Type': 'application/json' };
  if (key) headers['Idempotency-Key'] = key;
  return { headers };
}

function requireStatus(response, status, step) {
  if (response.status !== status) throw new Error(step + ' returned ' + response.status);
  return response;
}

function login(url, email, password) {
  requireStatus(http.post(url + '/login', { username: email, password }), 200, 'login');
}

function buyer(prefix, index) {
  return {
    email: prefix + (index <= hot ? '-hot-' : '-normal-') + index + '@example.test',
    first_name: 'Guest', last_name: 'Customer', password,
  };
}

function remaining(id) {
  const body = requireStatus(http.get(stockUrl(id)), 200, 'read stock').json();
  if (body.menu_item_id !== id) throw new Error('Unexpected menu item');
  return body.remaining;
}

export function setup() {
  const prefix = __ENV.USER_PREFIX || 'stock-' + Date.now();
  if (!/^[a-z0-9.-]{1,44}$/.test(prefix)) throw new Error('Use a short, fresh lowercase USER_PREFIX');
  login(targets[0], admin, adminPassword);
  if (remaining(hotId) != null || remaining(normalId) != null) {
    throw new Error('Use two unlimited demo items on a fresh stack');
  }
  for (let i = 1; i <= hot + normal; ) {
    const requests = [];
    for (; i <= hot + normal && requests.length < 16; i++) {
      requests.push(['POST', targets[(i - 1) % targets.length] + '/signup', JSON.stringify(buyer(prefix, i)), json()]);
    }
    for (const response of http.batch(requests)) requireStatus(response, 201, 'signup with a fresh prefix');
  }
  requireStatus(http.put(stockUrl(hotId), JSON.stringify({ remaining: stock }), json()), 200, 'set stock');
  if (remaining(hotId) !== stock) throw new Error('Incorrect initial stock');
  return { prefix, startAt: Date.now() + prep };
}

function snapshot(url) {
  const cart = requireStatus(http.get(url + '/cart?latest=true'), 200, 'get cart').json();
  if (!/^[1-9]\d*$/.test(cart.cart_id) || typeof cart.cart_id !== 'string'
      || !Number.isSafeInteger(cart.cart_version) || cart.cart_version < 0) {
    throw new Error('Invalid cart identity or version');
  }
  return cart;
}

function guard(cart) {
  return { expected_cart_id: cart.cart_id, expected_cart_version: cart.cart_version };
}

function checkout(data, index) {
  const isHot = index <= hot;
  // Rotate each class independently so normal traffic also reaches each instance.
  const url = targets[(index - 1 - (isHot ? 0 : hot)) % targets.length];
  const item = isHot ? hotId : normalId;
  const user = buyer(data.prefix, index);
  const key = data.prefix + '-' + index;
  // Spread BCrypt work over the preparation interval to isolate inventory contention.
  const signInAt = data.startAt - prep + prep * 0.65 * (index - 1) / (hot + normal);
  sleep(Math.max(0, signInAt - Date.now()) / 1000);
  login(url, user.email, password);
  const before = snapshot(url);
  if (before.order_items.length !== 0) throw new Error('Expected an empty cart');
  requireStatus(http.post(url + '/cart', JSON.stringify({ menu_id: item, ...guard(before) }),
    json('add-' + key)), 200, 'guarded add');
  const after = snapshot(url);
  const lines = after.order_items;
  if (after.cart_id !== before.cart_id || after.cart_version !== before.cart_version + 1
      || lines.length !== 1 || lines[0].menu_item_id !== item || lines[0].quantity !== 1) {
    throw new Error('Cart did not contain exactly one unit of the requested item');
  }
  const body = JSON.stringify({
    ...guard(after), cardholder_name: 'Guest Customer', card_number: '4242424242424242', expiry: '12/30', cvv: '123',
  });
  const params = {
    ...json('pay-' + key), tags: { name: 'POST /payments/checkout', traffic: isHot ? 'hot' : 'normal' },
    responseCallback: isHot ? http.expectedStatuses(200, 409, 503) : http.expectedStatuses(200),
  };
  late.add(Date.now() >= data.startAt ? 1 : 0);
  sleep(Math.max(0, data.startAt - Date.now()) / 1000);
  const started = Date.now();
  for (let attempt = 0; ; attempt++) {
    const response = http.post(url + '/payments/checkout', body, params);
    const result = response.json();
    const deferred = isHot && response.status === 503 && result.code === 'STOCK_BUSY'
      && response.headers['Retry-After'] === '1';
    busy.add(deferred ? 1 : 0);
    if (deferred && attempt < retries) {
      sleep(1 + Math.random() * 0.3);
      continue;
    }
    const ok = response.status === 200 && result.status === 'PAID' && result.id > 0;
    const short = isHot && response.status === 409 && result.code === 'OUT_OF_STOCK';
    if (!ok && !short) throw new Error('Unexpected checkout ' + response.status + ' ' + result.code);
    paid.add(isHot && ok ? 1 : 0);
    out.add(short ? 1 : 0);
    others.add(!isHot && ok ? 1 : 0);
    (isHot ? hotLatency : normalLatency).add(Date.now() - started);
    return;
  }
}

export default function (data) {
  try {
    checkout(data, __VU);
    failed.add(0);
  } catch (error) {
    failed.add(1);
    console.error('Buyer ' + __VU + ': ' + error.message);
  }
}

export function teardown() {
  login(targets[0], admin, adminPassword);
  check(remaining(hotId), { 'limited item sold exactly to zero': left => left === 0 });
  check(remaining(normalId), { 'normal item is still unlimited': left => left == null });
  requireStatus(http.del(stockUrl(hotId)), 200, 'remove test limit');
  check(remaining(hotId), { 'test limit removed': left => left == null });
}
