# Blinkut Flash Sale — Java 21 & Spring Boot 3 Platform

[![CI](https://github.com/DarkLord13-cmyk/blinkut-flash-sale/actions/workflows/ci.yml/badge.svg)](https://github.com/DarkLord13-cmyk/blinkut-flash-sale/actions/workflows/ci.yml)

- **Live Ops Dashboard (Vercel)**: https://blinkut-flash-sale-dashboard.vercel.app/
- **Live Backend API (Railway)**: https://gateway-edge-production.up.railway.app
- **Live OpenAPI 3.1 Spec**: https://gateway-edge-production.up.railway.app/openapi.yaml
- **Live Prometheus Metrics**: https://gateway-edge-production.up.railway.app/metrics

Zero-oversell flash sale platform built with **Java 21**, **Spring Boot 3.4.3**, **Maven multi-module microservices**, **PostgreSQL 16** (plus zero-dependency H2 PostgreSQL-mode TCP server for instant local multi-JVM runs), **Transactional Outbox + Partitioned Event Stream**, **CQRS Read Model**, **Spike Protection**, **Prometheus RED Metrics + Live Dashboard**, **AI Ops Copilot + Java MCP Stdio Server**, **Chaos Recovery**, **DLQ Replay**, **Nearest-Store Fulfillment**, **Restock Velocity Suggestions**, and **Kubernetes Helm Chart**.

## Architecture (7 Spring Boot Microservices + Event Backbone)

See [ARCHITECTURE.md](ARCHITECTURE.md) for the full Mermaid diagram, ER data model, consistency model, hardest race condition, broker rationale, and 10x failure-mode analysis.

| Module | Port | Responsibility |
| --- | ---: | --- |
| `blinkut-common` | lib | Config, HS256 JWT & service HMAC auth (`AuthUtil`), exact webhook HMAC signer/verifier (`WebhookSigner`), structured JSON logger (`JsonLogger`), RED metrics (`RedMetrics` + `/metrics`), `EventBroker`, `OutboxRepository`, `SchemaInitializer` |
| `gateway-service` | `3000` | Public API contract, JWT auth, token-bucket rate limiter (`429 + Retry-After`), virtual waiting room, backpressure gate, circuit breaker, `/dashboard`, `/openapi.yaml` |
| `catalog-service` | `3001` | CQRS read model (`catalog-cg`), TTL + event-invalidated cache, stays up when inventory is slow, stream replay, nearest-store geo lookup, restock velocity |
| `inventory-service` | `3002` | Source of truth per store/product, atomic conditional `UPDATE` + `CHECK (available+reserved+sold=total_stock)`, `@Scheduled` TTL reaper, transactional outbox relay (also starts H2 TCP server `:9092` in local mode) |
| `checkout-service` | `3003` | Checkout saga (`reserve -> payment -> confirm/compensate`), `Idempotency-Key`, exact raw-body `X-Signature` webhook verification, webhook dedup, `@Scheduled` timeout compensation reaper, transactional outbox |
| `notification-worker` | `3004` | Independent consumer (`notification-cg`), idempotent inbox, retry + backoff, Dead-Letter Queue (DLQ) & replay API |
| `mock-payment-service` | `3005` | Delayed, signed, optionally-failing payment webhook simulator |
| `ai-ops-service` | `3006` | HTTP AI Ops Copilot (`POST /api/ai-ops/ask`) & pure Java JSON-RPC 2.0 MCP stdio server (`--mcp`) |

## Required Contract & Test Hooks

- `POST /api/eval/setup` (`ENABLE_EVAL_HOOKS=true`): `{ "store_id", "product_id", "stock", "users" }` → `{ "users": [{ "id", "token" }] }`
- `GET /api/stores/:storeId/products`: Cached CQRS catalog read model (`X-Cache: HIT|MISS`)
- `POST /api/cart/reserve`: `{ "store_id", "product_id", "qty" }` → `201 { "reservation_id" }` (`409` sold out, `429` + `Retry-After` when shedding load; supports `?fallback_nearest=true`)
- `POST /api/checkout`: Header `Idempotency-Key`, body `{ "reservation_id" }` → `201 { "id", "status" }` (idempotent replay on duplicate key)
- `POST /api/payments/webhook`: Verifies exact raw-body signature:
  `X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>`
  with `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`
- `GET /api/orders/:id`: Returns order status (`CONFIRMED` once paid, `FAILED` on declined/timed-out payment)

Contracts:
- OpenAPI 3.1: [docs/openapi.yaml](docs/openapi.yaml)
- Event Schemas: [docs/events/event-schemas.json](docs/events/event-schemas.json)

## Environment Configuration (`.env.example`)

Copy [`.env.example`](.env.example) to configure ports, database URL, Redis URL, rate limits, waiting room, circuit breaker, and webhook secret. Never commit real production secrets — only the evaluator-mandated test secret (`whsec_aiopen_r2_test`) and local dev placeholders are referenced.

## Test Logins & Auth Tokens

This API uses stateless HS256 JWT Bearer tokens (no hardcoded user passwords):
- **Automated eval hook**: `POST /api/eval/setup` with `{ "store_id": "store-1", "product_id": "iphone-16", "stock": 20, "users": 5 }` returns ready-to-use `{ "users": [{ "id": "eval_user_1", "token": "<jwt>" }] }`.
- **Interactive / manual token**: `POST /api/auth/token` with `{ "user_id": "demo-user" }` returns a valid Bearer JWT.
- **Grafana dashboard** (Docker Compose): `admin` / `admin` at `http://localhost:3007`.
- **Live Ops Dashboard**: `http://localhost:3000/dashboard` (no login required locally).

## Feature Status Checklist

| ID | Feature | Status | Evidence |
| --- | --- | --- | --- |
| M1 | Services, OpenAPI 3.1, Event JSON Schemas, JWT & Service Auth | ✅ Done | `docs/openapi.yaml`, `docs/events/event-schemas.json`, `401` / `403` tests pass |
| M2 | Inventory reserve/confirm/release with TTL & zero oversell | ✅ Done | 100 concurrent reserves for 20 units → exact 20 × `201` / 80 × `409`, `oversell_count=0`, TTL reaper verified |
| M3 | Checkout saga, idempotency, signed webhooks, compensation | ✅ Done | `Idempotency-Key` replay, `401` bad sig, exact HMAC verify, dedup, `payment.failed` release verified |
| M4 | Outbox pattern, idempotent consumers, per-product order, replay | ✅ Done | Transactional outbox + `processed_events` + `product_seq` + `POST /api/admin/catalog/replay` verified |
| M5 | Rate limiting, waiting room, backpressure, caching, degradation | ✅ Done | `429 + Retry-After`, waiting room queue/admission, catalog `200` fast during 1500ms slow inventory |
| M6 | Load tests (k6, Locust, reproducible benchmark) | ✅ Done | `loadtests/k6_flash_sale.js`, `loadtests/locustfile.py`, `loadtests/results.json` |
| M7 | Structured logs w/ correlation IDs, RED metrics, dashboard, AI Ops + MCP | ✅ Done | `/metrics`, `/dashboard`, `POST /api/ai-ops/ask`, `java -jar ai-ops-service.jar --mcp` |
| G1 | Chaos test (kill consumer mid-flow & recover) | ✅ Done | `SIGKILL` `notification-worker`, lag=24 buffered, restarted → lag=0, 5/5 recovered |
| G2 | Dead-letter queue (DLQ) with replay tool | ✅ Done | Poison message → DLQ → `POST /api/admin/dlq/replay` & `scripts/dlq_replay.mjs` |
| Bonus | Nearest-store stock fulfillment | ✅ Done | `?fallback_nearest=true` (`store-1` sold out → fulfilled from `store-2`) |
| Bonus | Restock suggestions from sales velocity | ✅ Done | `GET /api/admin/restock-suggestions` |
| Bonus | Kubernetes / Helm manifests | ✅ Done | `deploy/helm/blinkut-flash-sale/` |

## Setup & Quick Start

### 1. Build & Run Unit Tests (Maven)
```bash
mvn package
```

### 2A. Run Locally (7 Separate Spring Boot JVMs, H2 PostgreSQL-mode TCP Server)
```bash
node scripts/start_all.mjs
```

### 2B. Run with Docker Compose (PostgreSQL 16 + Redis 7 + Prometheus + Grafana)
```bash
docker compose up --build
```

### 2C. Deploy to Kubernetes with Helm
```bash
helm upgrade --install blinkut ./deploy/helm/blinkut-flash-sale
```

## Verification & Benchmark Evidence

With the 7 Spring Boot JVMs running:
```bash
node scripts/test_suite.mjs        # Full M1-M7, G2 DLQ & Bonus E2E suite (9/9)
node scripts/chaos_test.mjs        # G1: SIGKILL notification-worker JVM & recover
node loadtests/run_benchmark.mjs   # M6: Load benchmark -> loadtests/results.json
node scripts/dlq_replay.mjs        # G2: Inspect / replay DLQ messages
node scripts/simulate_incident.mjs # Inject 20:03 checkout spike logs for AI Ops
```

### Verified Docker Compose Benchmarks (PostgreSQL 16 + Redis 7 Streams)
- **Hot-SKU reserves** (800 reqs, 60 concurrency, stock=250): **386.3 RPS**, **p50 = 81.63 ms**, **p95 = 448.01 ms**, `250 × 201`, `550 × 409`, **error rate = 0%**, **`oversell_count = 0`**.
- **Cached CQRS catalog reads** (1,200 reqs, 60 concurrency): **861.2 RPS**, **p50 = 54.17 ms**, **p95 = 171.78 ms**, `1200 × 200`, **error rate = 0%**.

### Verified Live Deployment (Railway + Vercel)
- **Railway** (5-service layout via `Dockerfile.group` + `scripts/run_group.sh`): `Postgres`, `Redis`, `inventory`, `gateway-edge`, `checkout-workers` — all **HEALTHY**, `streamBackend = "redis-streams"`, `oversell_count = 0`, 25 parallel reserves on stock=5 → exact `5 × 201`, checkout saga + exact HMAC webhook → `CONFIRMED`.
- **Vercel Dashboard**: https://blinkut-flash-sale-dashboard.vercel.app/ live and connected to Railway (`OVERSELL COUNT: 0`).

## AI Ops Copilot & Java MCP Server

```json
{
  "mcpServers": {
    "blinkut-ai-ops": {
      "command": "java",
      "args": ["-jar", "ai-ops-service/target/ai-ops-service-1.0.0.jar", "--mcp"]
    }
  }
}
```
Exposes: `diagnose_incident`, `trace_correlation_id`, `query_logs`, `get_red_metrics`.

## AI Usage Log

| Area | AI Assistance Used | Human Verification / Review |
| --- | --- | --- |
| Initial scaffolding & architecture | Drafted multi-module Maven layout (`blinkut-common` + 7 Spring Boot 3.4.3 services), OpenAPI 3.1 contract, event schemas, and Helm chart | Reviewed service boundaries, env config, and exact required endpoints/headers |
| Initial prototype migration | Initially prototyped in Node.js, then ported completely to Java 21 + Spring Boot 3.4.3 per stack preference | Verified `mvn package` (`BUILD SUCCESS` across all 9 modules) and JUnit 5 tests |
| Concurrency, saga & webhook logic | Generated atomic conditional stock `UPDATE`, `FOR UPDATE` confirmation/release state machine, `Idempotency-Key`, and exact `X-Signature` HMAC verification | Verified via live 7-JVM E2E suite (9/9), 100-way concurrent reserve test (`oversell_count = 0`), and invalid-signature `401` checks |
| Observability, chaos & load testing | Drafted structured JSONL logger, Prometheus RED exporter, live dashboard, Java `--mcp` server, chaos test, and k6/Locust/Node benchmarks | Executed live chaos test (`SIGKILL` + recovery to `lag = 0`), AI Ops `20:03` incident query, and benchmark producing `loadtests/results.json` |
