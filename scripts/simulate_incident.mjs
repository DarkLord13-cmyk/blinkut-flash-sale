import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const logDir = path.resolve(__dirname, '..', process.env.DATA_DIR || 'data', 'logs');
fs.mkdirSync(logDir, { recursive: true });
const logFile = path.join(logDir, 'system.jsonl');
const baseDate = new Date().toISOString().slice(0, 10);
const lines = [];

for (let i = 1; i <= 18; i++) {
  const cid = `corr-2003-spike-${String(i).padStart(2, '0')}`;
  const sec = String((i * 3) % 60).padStart(2, '0');
  const ts = `${baseDate}T20:03:${sec}.120Z`;
  lines.push(JSON.stringify({
    ts, level: 'error', service: 'checkout-service', msg: 'inventory_call_failed',
    route: '/internal/checkout', status: 504, code: 'INVENTORY_TIMEOUT', duration_ms: 812 + i * 17,
    correlation_id: cid, error: 'Upstream inventory reserve timed out due to hot-row lock contention',
  }));
}
fs.appendFileSync(logFile, lines.join('\n') + '\n');
console.log(`Injected ${lines.length} structured incident log entries for 20:03 UTC into ${logFile}`);
