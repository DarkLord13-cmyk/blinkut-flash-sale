import { spawn } from 'node:child_process';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const rootDir = path.resolve(__dirname, '..');

const SERVICES = [
  { name: 'inventory', jar: 'inventory-service/target/inventory-service-1.0.0.jar', url: 'http://127.0.0.1:3002/health' },
  { name: 'catalog', jar: 'catalog-service/target/catalog-service-1.0.0.jar', url: 'http://127.0.0.1:3001/health' },
  { name: 'mock-payment', jar: 'mock-payment-service/target/mock-payment-service-1.0.0.jar', url: 'http://127.0.0.1:3005/health' },
  { name: 'checkout', jar: 'checkout-service/target/checkout-service-1.0.0.jar', url: 'http://127.0.0.1:3003/health' },
  { name: 'notification', jar: 'notification-worker/target/notification-worker-1.0.0.jar', url: 'http://127.0.0.1:3004/health' },
  { name: 'ai-ops', jar: 'ai-ops-service/target/ai-ops-service-1.0.0.jar', url: 'http://127.0.0.1:3006/health' },
  { name: 'gateway', jar: 'gateway-service/target/gateway-service-1.0.0.jar', url: 'http://127.0.0.1:3000/health' },
];

const children = [];
let shuttingDown = false;

function waitForHealth(url, timeoutMs = 45000) {
  return new Promise((resolve, reject) => {
    const start = Date.now();
    const tick = async () => {
      try {
        const resp = await fetch(url);
        if (resp.ok) return resolve();
      } catch {}
      if (Date.now() - start > timeoutMs) return reject(new Error(`Timed out waiting for ${url}`));
      setTimeout(tick, 250);
    };
    tick();
  });
}

function startSvc(svc, silent) {
  const child = spawn('java', ['-Xmx256m', '-jar', path.join(rootDir, svc.jar)], {
    cwd: rootDir,
    env: { ...process.env, LOG_SILENT: silent ? 'true' : (process.env.LOG_SILENT || 'false') },
    stdio: silent ? 'ignore' : 'inherit',
  });
  child.on('exit', (code) => {
    if (!shuttingDown && code !== 0) console.error(`[supervisor] ${svc.name} exited (code=${code})`);
  });
  children.push(child);
}

async function main() {
  const silent = process.env.LOG_SILENT === 'true';
  console.log('Starting Blinkut Flash Sale (7 Java 21 / Spring Boot 3.4.3 microservices)...');
  // Boot inventory first so the shared H2 TCP server (port 9092) is listening
  startSvc(SERVICES[0], silent);
  await waitForHealth(SERVICES[0].url);
  console.log(`  [READY] ${SERVICES[0].name.padEnd(14)} -> ${SERVICES[0].url}`);

  for (const svc of SERVICES.slice(1)) {
    startSvc(svc, silent);
  }
  await Promise.all(SERVICES.slice(1).map(async (svc) => {
    await waitForHealth(svc.url);
    console.log(`  [READY] ${svc.name.padEnd(14)} -> ${svc.url}`);
  }));

  console.log('\nAll 7 Spring Boot microservices are UP!');
  console.log('  Gateway API : http://127.0.0.1:3000');
  console.log('  Dashboard   : http://127.0.0.1:3000/dashboard');
  console.log('  OpenAPI     : http://127.0.0.1:3000/openapi.yaml');
  console.log('  MCP Server  : java -jar ai-ops-service/target/ai-ops-service-1.0.0.jar --mcp');
}

function shutdown() {
  if (shuttingDown) return;
  shuttingDown = true;
  for (const c of children) {
    try { c.kill('SIGTERM'); } catch {}
  }
  setTimeout(() => process.exit(0), 600);
}
process.on('SIGINT', shutdown);
process.on('SIGTERM', shutdown);

main().catch((err) => { console.error(err); shutdown(); process.exit(1); });
