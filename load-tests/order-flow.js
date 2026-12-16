// Order flow: an iteration signs in (LOGIN below: every time, or once per VU), lists the restaurants, reads one menu,
// adds 1-3 of its items, confirms the cart, pays (POST /payments/checkout) and lists orders, pausing 0.1-0.5 s between
// the steps and 0.2-1 s at the end. setup() signs up USER_COUNT users and VU n acts as user n, so no two VUs share a
// cart.
//
// Prerequisites: a backend with a menu (the demo seed: FLYWAY_LOCATIONS=classpath:db/migration,classpath:db/demo) and
// SECURITY_RATE_LIMIT_ENABLED=false (the signup and login buckets per IP and payment-checkout per user refuse the run
// otherwise). load-tests/bench/run.sh runs it on a throwaway stack of its own and keeps the run's numbers.
//
//   k6 run load-tests/order-flow.js
//
// Options (defaults): BASE_URL (http://localhost:8080), MANAGEMENT_URL (BASE_URL; the actuator's address, for the
// health check in setup), VUS (50), DURATION (30s), USER_COUNT (50, never fewer; VUS may not exceed it), USER_PASSWORD
// (LoadTest123!), USER_PREFIX (loadtest-<start time>), and these switches for what the run models:
//
// CATALOG=summary (default) lists restaurants without menus as the ordering page does. CATALOG=full uses the old
//   GET /restaurants/menu and defaults to the old checkout to reproduce the historical runs in docs/operations.md.
// CART_CONFIRM=guarded reads a snapshot before each add and before checkout, carries its cart_id and cart_version,
//   and assigns a new idempotency key to every edit. A failed edit stops this iteration before payment.
// CART_CONFIRM=versioned (default with summary) reads GET /cart before payment and submits its cart_version.
//   CART_CONFIRM=legacy (default with full) skips that read and field. Keep this switch fixed to compare catalogs.
// LOGIN=always (default) or once. always: every iteration starts with a login, since k6 empties a VU's cookie jar
//   after each iteration, so every checkout also pays for a BCrypt check and the latencies mix password hashing with
//   the DB-bound requests. once: a VU keeps its session (noCookiesReset); it signs in on its first iteration and
//   again after a 401.
// RATE=<iterations per second, a whole number> (default: unset). Unset: a closed loop of VUS users for DURATION. Each
//   user waits for its answers, so the run sends less when the server slows down, and its p99 understates what users
//   arriving at a steady rate would see. Set: iterations start at that rate for DURATION whatever the server does
//   (constant-arrival-rate), on at most VUS users at a time; k6 counts a start that found every user busy in
//   dropped_iterations. k6 takes the users in turn, so with LOGIN=once the first VUS iterations are the ones that
//   sign in: VUS logins within VUS / RATE seconds.
import http from 'k6/http';
import { check, group, sleep } from 'k6';
import { Rate, Trend, Counter } from 'k6/metrics';

// One fixed destination per VU. Setup and the health check use the first instance.
const destinations = (__ENV.BASE_URLS || __ENV.BASE_URL || 'http://localhost:8080')
  .split(',').map((url) => url.trim().replace(/\/+$/, ''));
const BASE_URL = destinations[Math.max(0, __VU - 1) % destinations.length];
// The actuator's base URL: BASE_URL unless the app serves it on a management port (MANAGEMENT_SERVER_PORT).
const MANAGEMENT_URL = (__ENV.MANAGEMENT_URL || BASE_URL).replace(/\/+$/, '');
const VU_COUNT = parsePositiveInt(__ENV.VUS || '50', 'VUS');
const DURATION = __ENV.DURATION || '30s';
const USER_COUNT = Math.max(parsePositiveInt(__ENV.USER_COUNT || '50', 'USER_COUNT'), 50);
const USER_PASSWORD = __ENV.USER_PASSWORD || 'LoadTest123!';
const USER_PREFIX = __ENV.USER_PREFIX || `loadtest-${Date.now()}`;
const LOGIN = __ENV.LOGIN || 'always';
const CATALOG = __ENV.CATALOG || 'summary';
const RESTAURANTS_PATH = CATALOG === 'summary' ? '/restaurants' : '/restaurants/menu';
const CART_CONFIRM = __ENV.CART_CONFIRM || (CATALOG === 'summary' ? 'versioned' : 'legacy');
// Iterations started per second; 0 (unset) is the closed loop. parseInt would read 2.5 as 2 and 1e3 as 1.
if (__ENV.RATE && !/^[1-9][0-9]*$/.test(__ENV.RATE)) {
  throw new Error(`RATE must be a positive whole number, got: ${__ENV.RATE}`);
}
const RATE = __ENV.RATE ? parsePositiveInt(__ENV.RATE, 'RATE') : 0;

if (LOGIN !== 'always' && LOGIN !== 'once') {
  throw new Error(`LOGIN must be always or once, got: ${LOGIN}`);
}
if (CATALOG !== 'summary' && CATALOG !== 'full') {
  throw new Error(`CATALOG must be summary or full, got: ${CATALOG}`);
}
if (CART_CONFIRM !== 'guarded' && CART_CONFIRM !== 'versioned' && CART_CONFIRM !== 'legacy') {
  throw new Error(`CART_CONFIRM must be guarded, versioned or legacy, got: ${CART_CONFIRM}`);
}
if (VU_COUNT > USER_COUNT) {
  throw new Error(`VUS (${VU_COUNT}) must be <= USER_COUNT (${USER_COUNT}) to avoid measuring same-user cart lock contention as system throughput.`);
}

export const options = {
  ...(RATE
    ? {
        scenarios: {
          arrivals: {
            executor: 'constant-arrival-rate',
            rate: RATE,
            timeUnit: '1s',
            duration: DURATION,
            preAllocatedVUs: VU_COUNT,
            maxVUs: VU_COUNT,
          },
        },
      }
    : { vus: VU_COUNT, duration: DURATION }),
  noCookiesReset: LOGIN === 'once',
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  thresholds: {
    checks: ['rate>0.95'],
    http_req_failed: ['rate<0.05'],
    checkout_success_rate: ['rate>0.95'],
  },
};

const checkoutTime = new Trend('checkout_latency_ms', true);
const successfulCheckouts = new Counter('successful_checkouts');
export const checkoutSuccessRate = new Rate('checkout_success_rate');

// Each VU has its own copy: whether its session cookie is still good. Only LOGIN=once reads it.
let signedIn = false;

// A 401 means the session is gone: the VU signs in again at its next iteration.
function authed(response) {
  if (response.status === 401) {
    signedIn = false;
  }
  return response;
}

function parsePositiveInt(value, name) {
  const parsed = Number.parseInt(value, 10);
  if (!Number.isFinite(parsed) || parsed < 1) {
    throw new Error(`${name} must be a positive integer, got: ${value}`);
  }
  return parsed;
}

function buildUser(index) {
  const suffix = String(index + 1).padStart(3, '0');
  return {
    email: `${USER_PREFIX}-${suffix}@example.test`,
    password: USER_PASSWORD,
    first_name: `Load${suffix}`,
    last_name: 'Tester',
  };
}

function jsonHeaders(extra = {}) {
  return {
    headers: {
      'Content-Type': 'application/json',
      ...extra,
    },
  };
}

function parseJson(response) {
  try {
    return response.json();
  } catch (e) {
    return null;
  }
}

function guardedAdd(menuId) {
  const cart = authed(http.get(`${BASE_URL}/cart`, { tags: { name: 'GET /cart' } }));
  const snapshot = parseJson(cart) || {};
  if (!check(cart, {
    'edit snapshot': (r) => r.status === 200 && typeof snapshot.cart_id === 'string' &&
      Number.isSafeInteger(snapshot.cart_version) && snapshot.cart_version >= 0,
  })) return false;
  const body = { menu_id: menuId, expected_cart_id: snapshot.cart_id, expected_cart_version: snapshot.cart_version };
  const key = `edit-${Date.now()}-${__VU}-${__ITER}-${Math.random().toString(36).slice(2)}`;
  function post(data, commandKey) {
    return authed(http.post(`${BASE_URL}/cart`, JSON.stringify(data), {
      ...jsonHeaders({ 'Idempotency-Key': commandKey }), tags: { name: 'POST /cart' },
    }));
  }
  let response = post(body, key);
  if (response.status === 409 && (parseJson(response) || {}).code === 'CART_RESTAURANT_CONFLICT') {
    response = post({ ...body, replace_cart: true }, key + '-switch');
  }
  return check(response, { 'guarded cart add': (r) => r.status >= 200 && r.status < 300 });
}

function emptyCart() {
  const cart = parseJson(authed(http.get(`${BASE_URL}/cart`, { tags: { name: 'GET /cart' } }))) || {};
  for (const item of cart.order_items || []) {
    authed(http.del(`${BASE_URL}/cart/items/${item.order_item_id}`, null, { tags: { name: 'DELETE /cart/items/{id}' } }));
  }
}

function randomIntInclusive(min, max) {
  return Math.floor(Math.random() * (max - min + 1)) + min;
}

function think() {
  sleep(0.1 + Math.random() * 0.4);
}

export function setup() {
  const users = [];
  const signupParams = {
    ...jsonHeaders(),
    tags: { name: 'POST /signup setup' },
    responseCallback: http.expectedStatuses({ min: 200, max: 399 }, 409),
  };

  for (let i = 0; i < USER_COUNT; i += 1) {
    const user = buildUser(i);
    users.push(user);

    const response = http.post(
      `${BASE_URL}/signup`,
      JSON.stringify(user),
      signupParams
    );

    check(response, {
      'setup signup created or already exists': (r) => r.status === 201 || r.status === 409,
    });
  }

  const health = http.get(`${MANAGEMENT_URL}/actuator/health`, { tags: { name: 'GET /actuator/health setup' } });
  check(health, {
    'setup actuator health is reachable': (r) => r.status === 200,
    'setup actuator health reports UP': (r) => (parseJson(r) || {}).status === 'UP',
  });

  return { users };
}

export default function (data) {
  const user = data.users[(__VU - 1) % data.users.length];

  if (LOGIN === 'always' || !signedIn) {
    group('01 login', () => {
      const payload = `username=${encodeURIComponent(user.email)}&password=${encodeURIComponent(user.password)}`;
      const response = http.post(`${BASE_URL}/login`, payload, {
        headers: { 'Content-Type': 'application/x-www-form-urlencoded;charset=UTF-8' },
        tags: { name: 'POST /login' },
      });
      signedIn = response.status === 200;
      check(response, {
        'login status 200': (r) => r.status === 200,
      });
    });

    think();
  }

  let restaurants = [];
  group('02 list restaurants', () => {
    const response = http.get(`${BASE_URL}${RESTAURANTS_PATH}`, { tags: { name: `GET ${RESTAURANTS_PATH}` } });
    restaurants = parseJson(response) || [];
    check(response, {
      'restaurants status 200': (r) => r.status === 200,
      'restaurants list is not empty': () => Array.isArray(restaurants) && restaurants.length > 0,
    });
  });

  if (!Array.isArray(restaurants) || restaurants.length === 0) {
    checkoutSuccessRate.add(false);
    return;
  }

  think();

  const restaurant = restaurants[randomIntInclusive(0, restaurants.length - 1)];
  let menu = [];
  group('03 get restaurant menu', () => {
    const response = http.get(`${BASE_URL}/restaurant/${restaurant.id}/menu`, {
      tags: { name: 'GET /restaurant/{id}/menu' },
    });
    menu = parseJson(response) || [];
    check(response, {
      'menu status 200': (r) => r.status === 200,
      'menu list is not empty': () => Array.isArray(menu) && menu.length > 0,
    });
  });

  if (!Array.isArray(menu) || menu.length === 0) {
    checkoutSuccessRate.add(false);
    return;
  }

  think();

  let editsOk = true;
  group('04 add 1-3 items to cart', () => {
    const itemCount = Math.min(randomIntInclusive(1, 3), menu.length);
    const start = randomIntInclusive(0, menu.length - 1);

    for (let i = 0; i < itemCount; i += 1) {
      const menuItem = menu[(start + i) % menu.length];
      if (CART_CONFIRM === 'guarded') {
        editsOk = guardedAdd(menuItem.id);
        if (!editsOk) return;
        think();
        continue;
      }
      let response = authed(http.post(
        `${BASE_URL}/cart`,
        JSON.stringify({ menu_id: menuItem.id }),
        { ...jsonHeaders(), tags: { name: 'POST /cart' } }
      ));
      if (response.status === 409) {
        // A cart holds one restaurant's items; a failed checkout in an earlier iteration can leave another
        // restaurant's items behind. Empty the cart and add the item again.
        emptyCart();
        response = authed(http.post(
          `${BASE_URL}/cart`,
          JSON.stringify({ menu_id: menuItem.id }),
          { ...jsonHeaders(), tags: { name: 'POST /cart' } }
        ));
      }
      check(response, {
        'add cart item status 2xx': (r) => r.status >= 200 && r.status < 300,
      });
      think();
    }
  });

  if (!editsOk) {
    checkoutSuccessRate.add(false);
    return;
  }
  let checkoutSucceeded = false;
  group('05 payment checkout', () => {
    const idempotencyKey = `k6-${Date.now()}-${__VU}-${__ITER}-${Math.random().toString(36).slice(2)}`;
    const payment = {
      cardholder_name: `${user.first_name} ${user.last_name}`,
      card_number: '4242424242424242',
      expiry: '12/30',
      cvv: '123',
    };
    if (CART_CONFIRM !== 'legacy') {
      const cart = authed(http.get(`${BASE_URL}/cart`, { tags: { name: 'GET /cart' } }));
      const { cart_version: version, cart_id: cartId } = parseJson(cart) || {};
      const confirmed = check(cart, {
        'cart status 200': (r) => r.status === 200,
        'guarded cart has an ID': () => CART_CONFIRM !== 'guarded' || typeof cartId === 'string',
        'cart has a valid version': () => Number.isSafeInteger(version) && version >= 0,
      });
      if (!confirmed) {
        checkoutSuccessRate.add(false);
        return;
      }
      payment.expected_cart_version = version;
      if (CART_CONFIRM === 'guarded') payment.expected_cart_id = cartId;
    }

    const response = authed(http.post(
      `${BASE_URL}/payments/checkout`,
      JSON.stringify(payment),
      {
        ...jsonHeaders({ 'Idempotency-Key': idempotencyKey }),
        tags: { name: 'POST /payments/checkout' },
      }
    ));
    const order = parseJson(response) || {};
    checkoutSucceeded = response.status === 200 && !!order.id && order.status === 'PAID';

    check(response, {
      'checkout status 200': (r) => r.status === 200,
      'checkout returns PAID order': () => checkoutSucceeded,
    });
    checkoutTime.add(response.timings.duration);
    if (checkoutSucceeded) successfulCheckouts.add(1);
    checkoutSuccessRate.add(checkoutSucceeded);
  });

  think();

  group('06 list orders', () => {
    const response = authed(http.get(`${BASE_URL}/orders`, { tags: { name: 'GET /orders' } }));
    const orders = parseJson(response) || [];
    check(response, {
      'orders status 200': (r) => r.status === 200,
      'orders list contains at least one order': () => Array.isArray(orders) && orders.length > 0,
    });
  });

  sleep(0.2 + Math.random() * 0.8);
}
