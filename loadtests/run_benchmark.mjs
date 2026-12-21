/**
 * Self-contained Node.js flash-sale load benchmark (k6 companion).
 * Reports RPS, p50/p95/p99 latency, status distribution, error rate, and oversell_count = 0.
 * Writes reproducible JSON output to loadtests/results.json.
 */
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const BASE_URL = process.env.BASE_URL || 'http://127.0.0.1:3000';
const STOCK = Number(process.env.STOCK || 250);
const TOTAL_RESERVES = Number(process.env.TOTAL_RESERVES || 800);
const TOTAL_CATALOG_READS = Number(process.env.TOTAL_CATALOG_READS || 1200);
const CONCURRENCY = Number(process.env.CONCURRENCY || 60);

function percentile(sorted, p) {
  if (!sorted.length) return 0;
  const idx = Math.min(sorted.length - 1, Math.floor((p / 100) * sorted.length));
  return Number(sorted[idx].toFixed(2));
}

async function runPool(items, concurrency, worker) {
  let idx = 0;
  const workers = Array.from({ length: concurrency }, async () => {
    while (true) {
      const i = idx++;
      if (i >= items.length) break;
      await worker(items[i], i);
    }
  });
  await Promise.all(workers);
}

async function main() {
  console.log(`=== Blinkut Flash Sale Benchmark against ${BASE_URL} ===`);
  const storeId = 'bench-store';
  const productId = 'bench-sku';

  const setupResp = await fetch(`${BASE_URL}/api/eval/setup`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json' },
    body: JSON.stringify({ store_id: storeId, product_id: productId, stock: STOCK, users: 100 }),
  });
  if (!setupResp.ok) throw new Error(`eval/setup failed: ${setupResp.status} ${await setupResp.text()}`);
  const { users } = await setupResp.json();

  // Phase 1: Hot-SKU concurrent reserve hammer
  const reserveLatencies = [];
  const reserveStatus = {};
  let unexpectedErrors = 0;
  const t0 = performance.now();

  await runPool(Array.from({ length: TOTAL_RESERVES }), CONCURRENCY, async (_, i) => {
    const u = users[i % users.length];
    const start = performance.now();
    try {
      const resp = await fetch(`${BASE_URL}/api/cart/reserve`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Authorization: `Bearer ${u.token}`,
        },
        body: JSON.stringify({ store_id: storeId, product_id: productId, qty: 1 }),
      });
      reserveLatencies.push(performance.now() - start);
      reserveStatus[resp.status] = (reserveStatus[resp.status] || 0) + 1;
      if (![201, 409, 429].includes(resp.status)) unexpectedErrors++;
    } catch {
      unexpectedErrors++;
      reserveStatus.ERR = (reserveStatus.ERR || 0) + 1;
    }
  });
  const reserveDurSec = (performance.now() - t0) / 1000;
  reserveLatencies.sort((a, b) => a - b);

  // Phase 2: Cached CQRS catalog read spike
  const catLatencies = [];
  const catStatus = {};
  const t1 = performance.now();
  await runPool(Array.from({ length: TOTAL_CATALOG_READS }), CONCURRENCY, async () => {
    const start = performance.now();
    try {
      const resp = await fetch(`${BASE_URL}/api/stores/${storeId}/products`);
      catLatencies.push(performance.now() - start);
      catStatus[resp.status] = (catStatus[resp.status] || 0) + 1;
      if (resp.status !== 200) unexpectedErrors++;
    } catch {
      unexpectedErrors++;
      catStatus.ERR = (catStatus.ERR || 0) + 1;
    }
  });
  const catDurSec = (performance.now() - t1) / 1000;
  catLatencies.sort((a, b) => a - b);

  // Audit oversell invariant
  const auditResp = await fetch(`${BASE_URL}/api/admin/audit`);
  const audit = await auditResp.json();
  const benchItem = audit.items.find((x) => x.store_id === storeId && x.product_id === productId);
  const actualReserved = reserveStatus[201] || 0;
  const oversellCount = Math.max(0, actualReserved - STOCK) + (audit.oversell_count || 0);

  const report = {
    timestamp: new Date().toISOString(),
    target: BASE_URL,
    config: { stock: STOCK, total_reserves: TOTAL_RESERVES, total_catalog_reads: TOTAL_CATALOG_READS, concurrency: CONCURRENCY },
    reserve_hammer: {
      rps: Number((TOTAL_RESERVES / reserveDurSec).toFixed(1)),
      duration_sec: Number(reserveDurSec.toFixed(2)),
      p50_ms: percentile(reserveLatencies, 50),
      p95_ms: percentile(reserveLatencies, 95),
      p99_ms: percentile(reserveLatencies, 99),
      status_counts: reserveStatus,
      reserved_ok: actualReserved,
      expected_max: STOCK,
    },
    catalog_reads: {
      rps: Number((TOTAL_CATALOG_READS / catDurSec).toFixed(1)),
      duration_sec: Number(catDurSec.toFixed(2)),
      p50_ms: percentile(catLatencies, 50),
      p95_ms: percentile(catLatencies, 95),
      p99_ms: percentile(catLatencies, 99),
      status_counts: catStatus,
    },
    error_rate_pct: Number(((unexpectedErrors / (TOTAL_RESERVES + TOTAL_CATALOG_READS)) * 100).toFixed(3)),
    oversell_count: oversellCount,
    inventory_row: benchItem,
  };

  fs.writeFileSync(path.join(__dirname, 'results.json'), JSON.stringify(report, null, 2));
  console.log(JSON.stringify(report, null, 2));

  if (oversellCount !== 0) {
    console.error(`FAIL: oversell_count=${oversellCount}`);
    process.exit(1);
  }
  console.log('PASS: oversell_count = 0!');
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
