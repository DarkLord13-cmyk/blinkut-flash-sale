# Blinkut Flash Sale — Architecture & Walkthrough Guide

## System Architecture

```mermaid
flowchart LR
  Client[Client / k6 Load Test] --> GW[API Gateway :3000<br/>Auth • TokenBucket • Waiting Room • Circuit Breaker]
  GW -->|Cached Read| CAT[Catalog Read Service :3001<br/>CQRS Read Model • Cache • Nearest Store • Restock]
  GW -->|Atomic Reserve| INV[Inventory Service :3002<br/>Source of Truth • TTL Reaper • Outbox Relay]
  GW -->|Idempotent Saga| CHK[Checkout Service :3003<br/>Idempotency • HMAC Webhook • Timeout Reaper]
  CHK --> PAY[Mock Payment :3005<br/>Delayed Signed Webhooks]
  PAY -->|X-Signature HMAC-SHA256| GW
  INV --> DB[(PostgreSQL 16 / SQLite WAL)]
  CHK --> DB
  INV -->|Outbox Relay| BRK((Redis Streams / Event Log<br/>blinkut:events))
  CHK -->|Outbox Relay| BRK
  BRK -->|catalog-cg| CAT
  BRK -->|notification-cg| NOTIF[Notification Worker :3004<br/>Idempotent Inbox • Retry • DLQ]
  OBS[Logs & RED Metrics] --> AI[AI Ops Copilot & MCP Server :3006]
  GW --> DASH[Live Dashboard /dashboard]
```

## Walkthrough Deep-Dive Answers

### 1. Consistency Model
- **Strong consistency (linearizable per SKU/store) on writes**: `Inventory Service` is the single source of truth. Every reservation uses an **atomic conditional `UPDATE`** inside a DB transaction (`UPDATE inventory SET available = available - $qty, reserved = reserved + $qty, product_seq = product_seq + 1 WHERE store_id = $1 AND product_id = $2 AND available >= $qty`), backed by a database `CHECK (available + reserved + sold = total_stock)` invariant. Overselling is impossible at the storage engine layer—not just in app code.
- **Eventual consistency (sub-second lag) on reads**: `Catalog Service` maintains a denormalized CQRS read model updated strictly from `blinkut:events` via the **Transactional Outbox pattern** (zero dual writes). Each event carries a monotonic `product_seq`, so out-of-order replays never regress state.
- **Idempotency everywhere**:
  - `POST /api/checkout` requires `Idempotency-Key` stored atomically with the order row & request SHA-256 hash.
  - `POST /api/payments/webhook` deduplicates by `event_id` (`webhook_dedup`) and guards terminal order transitions.
  - `inventory/confirm` and `inventory/release` are safe to call repeatedly.
  - Consumers maintain `processed_events(consumer_group, event_id)` in the same DB transaction as their side effect.

### 2. The Hardest Race Condition Hit
- **Webhook vs. TTL Expiration / Duplicate Retry Race**: When payment settles near the reservation TTL boundary, a delayed webhook confirming the order can race with the TTL reaper trying to expire and release the same reservation.
  - **Fix**: Row-level state machine locking (`SELECT ... FOR UPDATE` in Postgres / `BEGIN IMMEDIATE` in SQLite) inside `confirmReservation` and `releaseReservation`. State transitions are strictly one-way (`RESERVED -> CONFIRMED`, `RESERVED -> RELEASED/EXPIRED`). If `confirm` arrives after `EXPIRED`, it returns `409 INVALID_STATE_EXPIRED` instead of silently double-allocating inventory that may already have been re-reserved by another customer.

### 3. Why We Chose Redis Streams as the Event Backbone
- Compared to Kafka/Redpanda/RabbitMQ/SQS:
  - **Low operational footprint & sub-millisecond publish latency** at festival spikes, with native `XREADGROUP` consumer groups, `XACK`, `XAUTOCLAIM` recovery, and `XRANGE` full replay from `0-0`.
  - **Bonus synergy**: The same Redis cluster powers the Lua token-bucket rate limiter, virtual waiting room sorted sets, and catalog read cache in production.
  - **Trade-off acknowledged**: Unlike Kafka, Redis Streams is memory-bound unless aggressively trimmed (`MAXLEN ~`). For multi-month audit retention or >100k events/sec across dozens of downstream teams, we would migrate the broker adapter behind `shared/broker/` to **Redpanda / Kafka** partitioned by `product_id`.

### 4. What Breaks First at 10x Scale (30,000 RPS) & Mitigation Plan
1. **Hot-row lock contention on a single flash SKU (`store-1`, `iphone-16`)**: At 30k RPS hitting one Postgres row, row-level locks saturate CPU/I/O around ~3–5k updates/sec.
   - *Fix*: Shard hot SKU stock into N buckets (e.g., 16 sub-buckets per store+product) OR pre-load atomic reservation counters into Redis Lua scripts with asynchronous Postgres ledger reconciliation.
2. **Outbox relay polling latency**: Single poller querying `WHERE published = FALSE` becomes a bottleneck.
   - *Fix*: Switch to **Debezium / Postgres logical replication CDC** or `SELECT ... FOR UPDATE SKIP LOCKED` with multiple relay workers.
3. **Gateway Node.js single-process connection pool & HTTP parsing**:
   - *Fix*: Horizontal autoscaling (Helm HPA configured in `deploy/helm/`) behind L7 load balancer + `PgBouncer` transaction pooling.
4. **Synchronous webhook fan-in**: Burst of payment callbacks competing with checkout calls.
   - *Fix*: Separate webhook ingress route/pool that validates HMAC, pushes straight to a durable queue, and responds `200 OK` in <5ms while workers finalize sagas asynchronously.
