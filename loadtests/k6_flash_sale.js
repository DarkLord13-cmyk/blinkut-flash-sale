import http from 'k6/http';
import { check, sleep } from 'k6';
import { Counter } from 'k6/metrics';

const BASE_URL = __ENV.BASE_URL || 'http://127.0.0.1:3000';
const STOCK = Number(__ENV.STOCK || 200);
const USERS = Number(__ENV.USERS || 100);

const reservedOk = new Counter('reserved_ok');
const soldOut409 = new Counter('sold_out_409');
const shed429 = new Counter('load_shed_429');
const unexpectedErr = new Counter('unexpected_errors');

export const options = {
  scenarios: {
    flash_spike: {
      executor: 'ramping-vus',
      startVUs: 0,
      stages: [
        { duration: '5s', target: 50 },
        { duration: '15s', target: 150 },
        { duration: '5s', target: 0 },
      ],
    },
  },
  thresholds: {
    http_req_duration: ['p(95)<500'],
    unexpected_errors: ['count==0'],
  },
};

export function setup() {
  const res = http.post(
    `${BASE_URL}/api/eval/setup`,
    JSON.stringify({
      store_id: 'k6-store',
      product_id: 'k6-flash-sku',
      stock: STOCK,
      users: USERS,
    }),
    { headers: { 'Content-Type': 'application/json' } }
  );
  check(res, { 'setup 200': (r) => r.status === 200 });
  return { users: res.json('users') || [] };
}

export default function (data) {
  const u = data.users[__VU % Math.max(1, data.users.length)];
  const headers = {
    'Content-Type': 'application/json',
    Authorization: `Bearer ${u.token}`,
  };

  // 1. Read catalog (CQRS cached)
  const cat = http.get(`${BASE_URL}/api/stores/k6-store/products`);
  check(cat, { 'catalog 200': (r) => r.status === 200 });

  // 2. Hammer single hot SKU at single dark store
  const r = http.post(
    `${BASE_URL}/api/cart/reserve`,
    JSON.stringify({ store_id: 'k6-store', product_id: 'k6-flash-sku', qty: 1 }),
    { headers }
  );

  if (r.status === 201) {
    reservedOk.add(1);
    const resId = r.json('reservation_id');
    const c = http.post(
      `${BASE_URL}/api/checkout`,
      JSON.stringify({ reservation_id: resId }),
      { headers: { ...headers, 'Idempotency-Key': `k6-${resId}` } }
    );
    check(c, { 'checkout 201': (resp) => resp.status === 201 });
  } else if (r.status === 409) {
    soldOut409.add(1);
  } else if (r.status === 429) {
    shed429.add(1);
    check(r, { '429 has Retry-After': (resp) => Boolean(resp.headers['Retry-After']) });
  } else {
    unexpectedErr.add(1);
  }
  sleep(0.02);
}

export function teardown() {
  const audit = http.get(`${BASE_URL}/api/admin/audit`);
  const oversell = audit.json('oversell_count');
  check(audit, { 'oversell_count == 0': () => oversell === 0 });
  console.log(`FINAL AUDIT: oversell_count=${oversell}`);
}
