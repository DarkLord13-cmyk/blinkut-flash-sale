/**
 * G2 DLQ Inspector & Replay CLI Tool
 * Usage:
 *   node scripts/dlq_replay.mjs          # Lists DEAD messages
 *   node scripts/dlq_replay.mjs --replay # Replays all DEAD messages
 *   node scripts/dlq_replay.mjs --id 5   # Replays a specific DLQ id
 */
const BASE = process.env.BASE_URL || 'http://127.0.0.1:3000';
const args = process.argv.slice(2);

async function main() {
  const doReplay = args.includes('--replay');
  const idIdx = args.indexOf('--id');
  const specificId = idIdx !== -1 ? Number(args[idIdx + 1]) : null;

  const list = await (await fetch(`${BASE}/api/admin/dlq?status=DEAD`)).json();
  console.log(`DLQ DEAD count: ${list.count}`);
  for (const m of list.messages) {
    console.log(`  - [id=${m.id}] ${m.event_type} event_id=${m.event_id} retries=${m.retries} error="${m.error_message}"`);
  }

  if (doReplay || specificId) {
    const resp = await (await fetch(`${BASE}/api/admin/dlq/replay`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(specificId ? { id: specificId } : {}),
    })).json();
    console.log('Replay result:', JSON.stringify(resp, null, 2));
  }
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
