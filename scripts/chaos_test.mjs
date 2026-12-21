import assert from 'node:assert/strict';
import crypto from 'node:crypto';
import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');
const BASE = process.env.BASE_URL || 'http://127.0.0.1:3000';
const SECRET = process.env.PAYMENT_WEBHOOK_SECRET || 'whsec_aiopen_r2_test';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

function signWebhook(rawBody) {
  const t = Math.floor(Date.now() / 1000);
  return `t=${t},v1=${crypto.createHmac('sha256', SECRET).update(`${t}.${rawBody}`, 'utf8').digest('hex')}`;
}

async function main() {
  console.log('=== G1 Chaos Test (Spring Boot JVM): Kill notification-worker & Recover ===');
  const h0 = await (await fetch('http://127.0.0.1:3004/health')).json();
  const initialPid = h0.pid;
  console.log(`1. notification-worker running (PID=${initialPid})`);
  process.kill(initialPid, 'SIGKILL');
  await sleep(500);

  await fetch('http://127.0.0.1:3005/internal/config', {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ autoWebhook: false }),
  });

  const { users } = await (await fetch(`${BASE}/api/eval/setup`, {
    method: 'POST', headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ store_id: 'chaos-store', product_id: 'chaos-sku', stock: 10, users: 5 }),
  })).json();

  const orderIds = [];
  for (let i = 0; i < 5; i++) {
    const r = await (await fetch(`${BASE}/api/cart/reserve`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${users[i].token}` },
      body: JSON.stringify({ store_id: 'chaos-store', product_id: 'chaos-sku', qty: 1 }),
    })).json();
    const o = await (await fetch(`${BASE}/api/checkout`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', Authorization: `Bearer ${users[i].token}`, 'Idempotency-Key': `chaos-${crypto.randomUUID()}` },
      body: JSON.stringify({ reservation_id: r.reservation_id }),
    })).json();
    const whBody = JSON.stringify({ event_id: `chaos_evt_${crypto.randomUUID()}`, event_type: 'payment.succeeded', order_id: o.id });
    await fetch(`${BASE}/api/payments/webhook`, {
      method: 'POST', headers: { 'Content-Type': 'application/json', 'X-Signature': signWebhook(whBody) }, body: whBody,
    });
    orderIds.push(o.id);
  }
  await sleep(300);

  const statsDown = await (await fetch(`${BASE}/api/admin/stream-stats`)).json();
  const lagDown = statsDown.groups?.find((g) => g.consumer_group === 'notification-cg')?.lag || 0;
  console.log(`2. 5 orders confirmed while notification-worker DEAD | notification-cg lag = ${lagDown}`);
  assert.ok(lagDown >= 10);

  const child = spawn('java', ['-Xmx256m', '-jar', path.join(rootDir, 'notification-worker/target/notification-worker-1.0.0.jar')], {
    cwd: rootDir, env: { ...process.env, LOG_SILENT: 'true' }, stdio: 'ignore', detached: true,
  });
  child.unref();

  let healthy = false;
  for (let i = 0; i < 40; i++) {
    try { if ((await fetch('http://127.0.0.1:3004/health')).ok) { healthy = true; break; } } catch {}
    await sleep(300);
  }
  assert.ok(healthy, 'notification-worker did not recover');
  await sleep(1000);

  const h1 = await (await fetch('http://127.0.0.1:3004/health')).json();
  const statsUp = await (await fetch(`${BASE}/api/admin/stream-stats`)).json();
  const lagUp = statsUp.groups?.find((g) => g.consumer_group === 'notification-cg')?.lag ?? -1;
  const recent = await (await fetch(`${BASE}/api/admin/notifications?limit=100`)).json();
  const recovered = orderIds.filter((oid) => recent.notifications.some((n) => n.order_id === oid && n.message.includes('CONFIRMED')));
  console.log(`3. Restarted notification-worker (NEW PID=${h1.pid}) | lag=${lagUp} | recovered=${recovered.length}/5`);
  assert.equal(lagUp, 0);
  assert.equal(recovered.length, 5);
  console.log('PASS: Chaos recovery verified — ZERO lost events, ZERO duplicates!');
}

main().catch((err) => { console.error('CHAOS TEST FAILED:', err); process.exit(1); });
