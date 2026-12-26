# Live Deployment Guide (Railway Backend + Vercel Dashboard)

Because Vercel cannot host persistent Java/Spring Boot 3 JVMs, PostgreSQL, or Redis Streams, this project uses:

- **Backend (Java 21 + Spring Boot 3.4.3 + PostgreSQL + Redis Streams)**: **Railway**
- **Dashboard / Demo Console UI**: **Vercel** via [`vercel-dashboard/`](vercel-dashboard/)

---

## Step 1 — Deploy Backend on Railway

1. Go to https://railway.com/new → **Empty Project**.
2. Add two managed databases:
   - **+ New → Database → Add PostgreSQL** (name it `Postgres`)
   - **+ New → Database → Add Redis** (name it `Redis`)
3. Add the **7 Spring Boot services** from GitHub repo `DarkLord13-cmyk/blinkut-flash-sale` (same repo for all 7). For each service, set **Settings → Build → Dockerfile Path** to `Dockerfile`, and set the **Build Arg `SERVICE`** (under Variables or Build Args):

   | Railway Service Name | Build Arg `SERVICE` | Port Env Var | Public Domain? |
   | --- | --- | --- | --- |
   | `inventory` | `inventory-service` | `INVENTORY_PORT=3002` | No (private) |
   | `catalog` | `catalog-service` | `CATALOG_PORT=3001` | No (private) |
   | `checkout` | `checkout-service` | `CHECKOUT_PORT=3003` | No (private) |
   | `notification` | `notification-worker` | `NOTIFICATION_PORT=3004` | No (private) |
   | `mock-payment` | `mock-payment-service` | `MOCK_PAYMENT_PORT=3005` | No (private) |
   | `ai-ops` | `ai-ops-service` | `AI_OPS_PORT=3006` | No (private) |
   | `gateway` | `gateway-service` | `GATEWAY_PORT=3000` | **Yes** (Settings → Networking → Generate Domain, target port `3000`) |

4. Paste these **Shared Variables** (Railway Project → **Variables → Shared Variables → Raw Editor** — replace the two secrets with strong random strings):

```env
STORAGE_MODE=postgres
BROKER_MODE=redis
DATABASE_URL=${{Postgres.DATABASE_URL}}
SPRING_DATA_REDIS_URL=${{Redis.REDIS_URL}}
ENABLE_EVAL_HOOKS=true
PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test
JWT_SECRET=replace-with-random-jwt-secret
SERVICE_AUTH_SECRET=replace-with-random-service-secret
INVENTORY_URL=http://${{inventory.RAILWAY_PRIVATE_DOMAIN}}:3002
CATALOG_URL=http://${{catalog.RAILWAY_PRIVATE_DOMAIN}}:3001
CHECKOUT_URL=http://${{checkout.RAILWAY_PRIVATE_DOMAIN}}:3003
NOTIFICATION_URL=http://${{notification.RAILWAY_PRIVATE_DOMAIN}}:3004
MOCK_PAYMENT_URL=http://${{mock-payment.RAILWAY_PRIVATE_DOMAIN}}:3005
AI_OPS_URL=http://${{ai-ops.RAILWAY_PRIVATE_DOMAIN}}:3006
GATEWAY_URL=http://${{gateway.RAILWAY_PRIVATE_DOMAIN}}:3000
INVENTORY_PORT=3002
CATALOG_PORT=3001
CHECKOUT_PORT=3003
NOTIFICATION_PORT=3004
MOCK_PAYMENT_PORT=3005
AI_OPS_PORT=3006
GATEWAY_PORT=3000
```

> **Startup note**: Make sure `inventory` deploys first (or finishes booting before traffic hits `checkout`/`catalog`) since it initializes the PostgreSQL schema (`SchemaInitializer`).

### Railway Infrastructure as Code (`.railway/railway.ts`)

Railway deprecated legacy Config-as-Code (`railway.toml` / `railway.json`) in favor of **Infrastructure as Code (IaC)** using `.railway/railway.ts` (`railway/iac`).

This repo defines the live 5-service Railway Trial topology (`Postgres`, `Redis`, `inventory`, `checkout-workers`, `gateway-edge`) in [`.railway/railway.ts`](.railway/railway.ts), using `preserve()` so existing `JWT_SECRET` and `SERVICE_AUTH_SECRET` values stay in Railway and are never committed to Git.

```bash
cd .railway && npm install
npx @railway/cli@latest login
npx @railway/cli@latest link --project 58101bde-49fe-4f4d-a9a5-cd35ff669ea8
npx @railway/cli@latest config plan    # review diff (esp. Postgres/Redis image tags)
npx @railway/cli@latest config apply
```

> **Tip**: Run `npx @railway/cli@latest config plan` first to inspect any drift between your existing Railway `Postgres`/`Redis` template versions and the SDK defaults (`postgres-ssl:18` / `redis:8.2`) before applying.

---

## Step 2 — Deploy Dashboard UI on Vercel

1. Go to https://vercel.com/new and import `DarkLord13-cmyk/blinkut-flash-sale`.
2. Set **Root Directory** to `vercel-dashboard`.
3. Click **Deploy** (zero build command needed).
4. Open your live dashboard connected to Railway:
   ```
   https://<your-app>.vercel.app/?api=https://<your-gateway>.up.railway.app
   ```

---

## Step 3 — Incognito Smoke Test Checklist

Verify these in an incognito browser window:
- `GET https://<your-gateway>.up.railway.app/health` → `200 ok`
- `GET https://<your-gateway>.up.railway.app/openapi.yaml` → `200`
- `GET https://<your-gateway>.up.railway.app/api/stores/store-1/products` → `200`
- Open `https://<your-app>.vercel.app/?api=https://<your-gateway>.up.railway.app` → click **Run Setup → Reserve → Checkout**
