# Blinkut Flash Sale — Architecture (`ARCHITECTURE.md`)

## 1. High-Level System Diagram

```mermaid
flowchart LR
  Client[Client / k6 / Locust] --> GW[gateway-service :3000<br/>JWT Auth • TokenBucket • Waiting Room • Circuit Breaker]
  GW -->|Cached CQRS Read| CAT[catalog-service :3001<br/>Read Model • Event-Invalidated Cache • Geo • Velocity]
  GW -->|Atomic Reserve| INV[inventory-service :3002<br/>Source of Truth • TTL Reaper • Outbox Relay]
  GW -->|Idempotent Saga| CHK[checkout-service :3003<br/>Idempotency • HMAC Webhook • Timeout Reaper]
  CHK --> PAY[mock-payment-service :3005<br/>Delayed Signed Webhooks]
  PAY -->|X-Signature HMAC-SHA256| GW
  INV --> DB[(PostgreSQL 16 / H2 TCP PG-Mode)]
  CHK --> DB
  INV -->|Outbox Relay| BRK((Event Stream: blinkut:events<br/>partition_key = product_id))
  CHK -->|Outbox Relay| BRK
  BRK -->|catalog-cg| CAT
  BRK -->|notification-cg| NOTIF[notification-worker :3004<br/>Idempotent Inbox • Retries • DLQ]
  LOGS[Structured JSONL Logs & RED Metrics] --> AI[ai-ops-service :3006<br/>HTTP Copilot + Java MCP --mcp]
  GW --> DASH[Live Ops Dashboard /dashboard]
```

## 2. Data Model

```mermaid
erDiagram
  STORES ||--o{ INVENTORY : stocks
  INVENTORY ||--o{ RESERVATIONS : locks
  RESERVATIONS ||--o| ORDERS : converts_to
  INVENTORY ||--o{ CATALOG_READ_MODEL : projects_to
  ORDERS ||--o{ NOTIFICATIONS : triggers
  ORDERS ||--o{ SALES_EVENTS : records

  STORES {
    varchar store_id PK
    varchar name
    varchar city
    double lat
    double lng
  }
  INVENTORY {
    varchar store_id PK
    varchar product_id PK
    int total_stock
    int available
    int reserved
    int sold
    bigint product_seq
    bigint version
  }
  RESERVATIONS {
    varchar reservation_id PK
    varchar store_id
    varchar product_id
    varchar user_id
    int qty
    varchar status "RESERVED|CONFIRMED|RELEASED|EXPIRED"
    varchar expires_at
  }
  ORDERS {
    varchar id PK
    varchar reservation_id UK
    varchar user_id
    varchar store_id
    varchar product_id
    int qty
    int amount_paise
    varchar status "PENDING_PAYMENT|CONFIRMED|FAILED"
    varchar payment_ref
    varchar correlation_id
  }
  IDEMPOTENCY_KEYS {
    varchar idem_key PK
    varchar request_hash
    int response_code
    text response_body
  }
  WEBHOOK_DEDUP {
    varchar event_id PK
    varchar order_id
  }
  OUTBOX {
    bigserial id PK
    varchar event_id UK
    varchar event_type
    varchar partition_key
    bigint product_seq
    text payload
    int published
  }
  EVENT_STREAM {
    bigserial id PK
    varchar stream_name
    varchar event_id UK
    varchar partition_key
    text envelope
  }
  CONSUMER_OFFSETS {
    varchar consumer_group PK
    varchar stream_name PK
    bigint last_id
  }
  PROCESSED_EVENTS {
    varchar consumer_group PK
    varchar event_id PK
  }
  CATALOG_READ_MODEL {
    varchar store_id PK
    varchar product_id PK
    int available
    int reserved
    int sold
    bigint last_seq
  }
  DLQ_MESSAGES {
    bigserial id PK
    varchar consumer_group
    varchar event_id
    text envelope
    text error_message
    varchar status "DEAD|REPLAYED"
  }
```

### Core Storage Invariant
Every inventory row enforces at the database constraint level:
```sql
CHECK (total_stock >= 0)
CHECK (available >= 0)
CHECK (reserved >= 0)
CHECK (sold >= 0)
CHECK (available + reserved + sold = total_stock)
```

## 3. Consistency Model, Hardest Race & Key Trade-Offs

### Consistency Model
- **Strong consistency (linearizable per store + SKU) on writes**: `inventory-service` executes atomic conditional updates (`UPDATE inventory SET available = available - ?, reserved = reserved + ?, product_seq = product_seq + 1 WHERE store_id = ? AND product_id = ? AND available >= ?`) in the same ACID transaction as the `reservations` insert and `outbox` insert. Zero dual writes.
- **Eventual consistency (sub-second) on reads**: `catalog-service` projects strictly from `blinkut:events` via `catalog-cg`. Every event carries a monotonic `product_seq`, so out-of-order replays never overwrite newer state.
- **End-to-end idempotency**: `Idempotency-Key` + SHA-256 request hash on checkout, `webhook_dedup` on payment callbacks, one-way state machine on confirm/release, and `processed_events(consumer_group, event_id)` in every consumer transaction.

### Hardest Race Condition Solved
- **Delayed payment webhook vs. TTL expiration reaper**: A payment callback arriving right as a reservation crosses `expires_at` can race with the reaper returning that unit to `available`.
- **Mitigation**: `SELECT ... FOR UPDATE` row locks + strict one-way status transitions (`RESERVED → CONFIRMED` or `RESERVED → EXPIRED/RELEASED`). Late confirmations after expiry fail loudly with `409 INVALID_STATE_EXPIRED` instead of silently double-selling stock.

### Trade-Offs & Broker Choice
- **Event Backbone**: Designed around partitioned append-only stream semantics (`blinkut:events`, `partition_key = product_id`) matching **Redis Streams** (`XADD` / `XREADGROUP` / `XACK` / `XRANGE` replay) with a durable JDBC stream fallback (`event_stream` + `consumer_offsets`) so the entire 7-JVM Spring Boot stack runs cleanly with zero external broker setup locally.
  - *Trade-off*: Redis Streams is lower-latency and lighter to operate than Kafka/Redpanda, though memory-bounded (`MAXLEN ~`). For multi-month immutable event retention or >100k events/sec, swapping `EventBroker` to **Kafka / Redpanda** keeps all service contracts unchanged.
- **Zero-dependency H2 TCP (local) vs. PostgreSQL 16 (production)**: Same SQL DDL (`MODE=PostgreSQL`), atomic conditional updates, and `CHECK` constraints across both.

### What Breaks First at 10x Scale (30,000 RPS)
1. **Single hot-row lock contention (`store-1`, `iphone-16`)**: Mitigate by sharding hot SKU inventory into N buckets or pre-loading counters into Redis Lua scripts with async DB ledger reconciliation.
2. **Polling outbox relay**: Replace `SELECT ... WHERE published = 0` polling with Debezium / Postgres logical replication CDC or `FOR UPDATE SKIP LOCKED` parallel workers.
3. **Gateway & webhook ingress contention**: Isolate payment webhook intake behind a dedicated async queue returning `200 OK` immediately after HMAC verification, and autoscale pods using the Helm HPA manifests in `deploy/helm/blinkut-flash-sale/`.
