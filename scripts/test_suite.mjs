import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');
const BASE = process.env.BASE_URL || 'http://127.0.0.1:3000';
const SECRET = process.env.PAYMENT_WEBHOOK_SECRET || 'whsec_aiopen_r2_test';
const SVC_SECRET = process.env.SERVICE_AUTH_SECRET || 'blinkut_internal_svc_secret_change_in_prod';

function signWebhook(rawBody, secret = SECRET) {
  const t = Math.floor(Date.now() / 1000);
  const v1 = crypto.createHmac('sha256', secret).update(`${t}.${rawBody}`, 'utf8').digest('hex');
  return { header: `t=${t},v1=${v1}` };
}

function signServiceToken(svc) {
  const ts = Math.floor(Date.now() / 1000);
  const sig = crypto.createHmac('sha256', SVC_SECRET).update(`${svc}.${ts}`).digest('hex');
  return `${svc}.${ts}.${sig}`;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const results = [];

async function test(name, fn) {
  const t0 = performance.now();
  try {
    await fn();
    console.log(`  [PASS] ${name} (${(performance.now() - t0).toFixed(0)}ms)`);
    results.push({ name, ok: true });
  } catch (err) {
    console.error(`  [FAIL] ${name}: ${err.message}`);
    results.push({ name, ok: false, error: err.message });
  }
}

async function main() {
  console.log('=== Blinkut Flash Sale (Java + Spring Boot 3) End-to-End Verification ===\n');

  await test('M1: OpenAPI spec & auth enforcement (401 without Bearer token)', async () => {
    const spec = await fetch(`${BASE}/openapi.yaml`);
    assert.equal(spec.status, 200);
    assert.ok((await spec.text()).includes('/api/cart/reserve'));
    const unauth = await fetch(`${BASE}/api/cart/reserve`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ store_id: 's1', product_id: 'p1', qty: 1 }),
    });
    assert.equal(unauth.status, 401);
  });

  await test('M2: Zero oversell under 100 concurrent reserves for 20 units', async () => {
    const setup = await fetch(`${BASE}/api/eval/setup`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ store_id: 'eval-store', product_id: 'hot-sku', stock: 20, users: 100 }),
    });
    assert.equal(setup.status, 200);
    const { users } = await setup.json();
    const responses = await Promise.all(users.map((u) => fetch(`${BASE}/api/cart/reserve`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${u.token}` },
      body: JSON.stringify({ store_id: 'eval-store', product_id: 'hot-sku', qty: 1 }),
    })));
    assert.equal(responses.filter((r) => r.status === 201).length, 20);
    assert.equal(responses.filter((r) => r.status === 409).length, 80);
    const audit = await (await fetch(`${BASE}/api/admin/audit`)).json();
    assert.equal(audit.oversell_count, 0);
  });

  await test('M2: Service auth enforced & reservation TTL expiry releases stock', async () => {
    const denied = await fetch('http://127.0.0.1:3002/internal/seed', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ store_id: 'ttl-store', product_id: 'ttl-sku', stock: 1 }),
    });
    assert.equal(denied.status, 403);
    await fetch(`${BASE}/api/eval/setup`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ store_id: 'ttl-store', product_id: 'ttl-sku', stock: 1, users: 1 }),
    });
    const r = await fetch('http://127.0.0.1:3002/internal/reserve', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Service-Token': signServiceToken('test-suite') },
      body: JSON.stringify({ store_id: 'ttl-store', product_id: 'ttl-sku', qty: 1, ttl_seconds: 1 }),
    });
    assert.equal(r.status, 201);
    await sleep(2500);
    const inv = await (await fetch('http://127.0.0.1:3002/internal/inventory/ttl-store/ttl-sku')).json();
    assert.equal(inv.available, 1);
    assert.equal(inv.reserved, 0);
  });

  await test('M3: Checkout saga, idempotency, exact HMAC webhook, dedup & compensation', async () => {
    await fetch('http://127.0.0.1:3005/internal/config', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ autoWebhook: false }),
    });
    const { users } = await (await fetch(`${BASE}/api/eval/setup`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ store_id: 'saga-store', product_id: 'saga-sku', stock: 2, users: 2 }),
    })).json();
    const resv = await (await fetch(`${BASE}/api/cart/reserve`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${users[0].token}` },
      body: JSON.stringify({ store_id: 'saga-store', product_id: 'saga-sku', qty: 1 }),
    })).json();
    assert.equal((await fetch(`${BASE}/api/checkout`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${users[0].token}` },
      body: JSON.stringify({ reservation_id: resv.reservation_id }),
    })).status, 400);

    const idemKey = `idem-${crypto.randomUUID()}`;
    const c1 = await fetch(`${BASE}/api/checkout`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${users[0].token}`, 'Idempotency-Key': idemKey },
      body: JSON.stringify({ reservation_id: resv.reservation_id }),
    });
    assert.equal(c1.status, 201);
    const o1 = await c1.json();
    const c2 = await fetch(`${BASE}/api/checkout`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${users[0].token}`, 'Idempotency-Key': idemKey },
      body: JSON.stringify({ reservation_id: resv.reservation_id }),
    });
    assert.equal(c2.headers.get('x-idempotent-replay'), 'true');
    assert.equal((await c2.json()).id, o1.id);

    const whBody = JSON.stringify({ event_id: `evt_${crypto.randomUUID()}`, event_type: 'payment.succeeded', order_id: o1.id });
    assert.equal((await fetch(`${BASE}/api/payments/webhook`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Signature': 't=123,v1=deadbeef' }, body: whBody,
    })).status, 401);
    const sig = signWebhook(whBody).header;
    assert.equal((await fetch(`${BASE}/api/payments/webhook`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Signature': sig }, body: whBody,
    })).status, 200);
    assert.equal((await (await fetch(`${BASE}/api/payments/webhook`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Signature': sig }, body: whBody,
    })).json()).duplicate, true);
    assert.equal((await (await fetch(`${BASE}/api/orders/${o1.id}`, {
      headers: { Authorization: `Bearer ${users[0].token}` },
    })).json()).status, 'CONFIRMED');

    // Failed payment compensation
    const resv2 = await (await fetch(`${BASE}/api/cart/reserve`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${users[1].token}` },
      body: JSON.stringify({ store_id: 'saga-store', product_id: 'saga-sku', qty: 1 }),
    })).json();
    const oFail = await (await fetch(`${BASE}/api/checkout`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${users[1].token}`, 'Idempotency-Key': `idem-${crypto.randomUUID()}` },
      body: JSON.stringify({ reservation_id: resv2.reservation_id }),
    })).json();
    const failBody = JSON.stringify({ event_id: `evt_${crypto.randomUUID()}`, event_type: 'payment.failed', order_id: oFail.id, reason: 'DECLINED' });
    await fetch(`${BASE}/api/payments/webhook`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Signature': signWebhook(failBody).header }, body: failBody,
    });
    const invAfter = await (await fetch('http://127.0.0.1:3002/internal/inventory/saga-store/saga-sku')).json();
    assert.equal(invAfter.sold, 1);
    assert.equal(invAfter.available, 1);
    await fetch('http://127.0.0.1:3005/internal/config', {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ autoWebhook: true, delayMs: 80 }),
    });
  });

  await test('M4: CQRS read model sync & full replay from offset 0', async () => {
    await sleep(300);
    const cat = await (await fetch(`${BASE}/api/stores/saga-store/products`)).json();
    const sku = cat.products.find((p) => p.product_id === 'saga-sku');
    assert.equal(sku.sold, 1);
    assert.equal(sku.available, 1);
    const rep = await (await fetch(`${BASE}/api/admin/catalog/replay`, { method: 'POST' })).json();
    assert.equal(rep.ok, true);
    assert.ok(rep.replayed > 0);
  });

  await test('M5: Rate limit 429+Retry-After, waiting room & catalog resilience when inventory slow', async () => {
    await fetch(`${BASE}/api/admin/spike-config`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ rate_limit_rps: 1, rate_limit_burst: 1 }),
    });
    const { users } = await (await fetch(`${BASE}/api/eval/setup`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ store_id: 'store-1', product_id: 'airpods-pro', stock: 50, users: 1 }),
    })).json();
    const tok = users[0].token;
    const r1 = await fetch(`${BASE}/api/cart/reserve`, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${tok}` }, body: JSON.stringify({ store_id: 'store-1', product_id: 'airpods-pro', qty: 1 }) });
    const r2 = await fetch(`${BASE}/api/cart/reserve`, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${tok}` }, body: JSON.stringify({ store_id: 'store-1', product_id: 'airpods-pro', qty: 1 }) });
    assert.ok(r1.status === 429 || r2.status === 429);
    assert.ok((r2.status === 429 ? r2 : r1).headers.get('retry-after'));

    await fetch(`${BASE}/api/admin/spike-config`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ rate_limit_rps: 2000, rate_limit_burst: 1000, waiting_room_enabled: true }),
    });
    const wr = await (await fetch(`${BASE}/api/cart/reserve`, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${tok}` }, body: JSON.stringify({ store_id: 'store-1', product_id: 'airpods-pro', qty: 1 }) })).json();
    const wrTok = wr.waiting_room.token;
    await sleep(300);
    assert.equal((await (await fetch(`${BASE}/api/waiting-room/status/${wrTok}`)).json()).status, 'ADMITTED');
    assert.equal((await fetch(`${BASE}/api/cart/reserve`, { method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${tok}`, 'X-Waiting-Room-Token': wrTok }, body: JSON.stringify({ store_id: 'store-1', product_id: 'airpods-pro', qty: 1 }) })).status, 201);
    await fetch(`${BASE}/api/admin/spike-config`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ waiting_room_enabled: false }) });

    await fetch('http://127.0.0.1:3002/internal/fault/latency', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ latency_ms: 1500 }) });
    const t0 = performance.now();
    assert.equal((await fetch(`${BASE}/api/stores/store-1/products`)).status, 200);
    assert.ok(performance.now() - t0 < 300);
    await fetch('http://127.0.0.1:3002/internal/fault/latency', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ latency_ms: 0 }) });
    await fetch(`${BASE}/api/admin/spike-config`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ reset_breaker: true }) });
  });

  await test('G2: Poison message moves to DLQ and replays cleanly', async () => {
    const poison = await (await fetch('http://127.0.0.1:3004/internal/test/inject-poison', {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ store_id: 'store-1', product_id: 'iphone-16' }),
    })).json();
    await sleep(1000);
    const dlq = await (await fetch(`${BASE}/api/admin/dlq?status=DEAD`)).json();
    const found = dlq.messages.find((m) => m.event_id === poison.event_id);
    assert.ok(found);
    const rep = await (await fetch(`${BASE}/api/admin/dlq/replay`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ id: found.id }),
    })).json();
    assert.equal(rep.replayed_count, 1);
  });

  await test('Bonus: Nearest-store fallback & restock velocity suggestions', async () => {
    const { users } = await (await fetch(`${BASE}/api/eval/setup`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ store_id: 'store-1', product_id: 'ps5-slim', stock: 0, users: 1 }) })).json();
    await fetch(`${BASE}/api/eval/setup`, { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ store_id: 'store-2', product_id: 'ps5-slim', stock: 5, users: 0 }) });
    await sleep(300);
    const fb = await fetch(`${BASE}/api/cart/reserve?fallback_nearest=true`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${users[0].token}` },
      body: JSON.stringify({ store_id: 'store-1', product_id: 'ps5-slim', qty: 1, lat: 12.9784, lng: 77.6408 }),
    });
    assert.equal(fb.status, 201);
    const fbJson = await fb.json();
    assert.equal(fbJson.fallback_nearest, true);
    assert.equal(fbJson.fulfilled_store_id, 'store-2');
    const restock = await (await fetch(`${BASE}/api/admin/restock-suggestions`)).json();
    assert.ok(restock.suggestions.length > 0);
  });

  await test('M7: RED metrics, Dashboard, AI Ops Copilot & Java MCP stdio server', async () => {
    assert.ok((await (await fetch(`${BASE}/metrics`)).text()).includes('http_requests_total'));
    assert.equal((await fetch(`${BASE}/dashboard`)).status, 200);
    await new Promise((res) => spawn(process.execPath, [path.join(rootDir, 'scripts/simulate_incident.mjs')], { cwd: rootDir }).on('close', res));
    const ai = await (await fetch(`${BASE}/api/ai-ops/ask`, {
      method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ question: 'why did checkout errors spike at 20:03?' }),
    })).json();
    assert.ok(ai.matched_events >= 10);
    assert.ok(ai.root_cause.includes('20:03'));

    const mcpOut = await new Promise((resolve, reject) => {
      const mcp = spawn('java', ['-Xmx128m', '-jar', path.join(rootDir, 'ai-ops-service/target/ai-ops-service-1.0.0.jar'), '--mcp'], { cwd: rootDir });
      let buf = '';
      mcp.stdout.on('data', (d) => (buf += d.toString()));
      mcp.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'initialize', params: {} }) + '\n');
      mcp.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 2, method: 'tools/list' }) + '\n');
      mcp.stdin.write(JSON.stringify({ jsonrpc: '2.0', id: 3, method: 'tools/call', params: { name: 'diagnose_incident', arguments: { question: 'why did checkout errors spike at 20:03?' } } }) + '\n');
      setTimeout(() => { mcp.kill(); resolve(buf); }, 2500);
      mcp.on('error', reject);
    });
    assert.ok(mcpOut.includes('diagnose_incident'));
    assert.ok(mcpOut.includes('20:03'));
  });

  const failed = results.filter((r) => !r.ok);
  console.log(`\n=== SUMMARY: ${results.length - failed.length}/${results.length} PASSED ===`);
  if (failed.length > 0) process.exit(1);
}

main().catch((err) => { console.error(err); process.exit(1); });
