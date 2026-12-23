# Live Deployment Guide (Render Backend + Vercel Dashboard)

Because Vercel cannot host persistent Java/Spring Boot 3 JVMs, PostgreSQL, or Redis Streams, this project uses a clean split deployment:

- **Backend (Java 21 + Spring Boot 3.4.3 + PostgreSQL + Redis Streams)**: **Render** via [`render.yaml`](render.yaml)
- **Dashboard / Demo Console UI**: **Vercel** via [`vercel-dashboard/`](vercel-dashboard/)

## Step 1 — Deploy Backend on Render
1. Open https://dashboard.render.com → **New +** → **Blueprint**.
2. Connect GitHub repo `DarkLord13-cmyk/blinkut-flash-sale` (Render detects [`render.yaml`](render.yaml) automatically).
3. When prompted for secrets, provide values for:
   - `JWT_SECRET` (any strong random string)
   - `SERVICE_AUTH_SECRET` (any strong random string)
   - *(Already pre-set in `render.yaml`)*: `STORAGE_MODE=postgres`, `BROKER_MODE=redis`, `ENABLE_EVAL_HOOKS=true`, `PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test`.
4. Copy the public URL of **`blinkut-gateway`** (e.g. `https://blinkut-gateway.onrender.com`).

> **Note**: Render Blueprint free tier uses `type: pserv` (private services) on some plans — if Render prompts to upgrade private services, switch them to **Railway** (same repo + `Dockerfile` + `ARG SERVICE=...`) or a single small VM running `docker compose up -d --build`.

## Step 2 — Deploy Dashboard UI on Vercel
1. Open https://vercel.com/new and import `DarkLord13-cmyk/blinkut-flash-sale`.
2. Set **Root Directory** to `vercel-dashboard`.
3. Click **Deploy** (zero build command needed).
4. Open your Vercel URL with your backend attached:
   ```
   https://<your-app>.vercel.app/?api=https://blinkut-gateway.onrender.com
   ```

## Step 3 — Incognito Smoke Test Checklist
Verify these return `200` / expected responses in an incognito browser window:
- `GET https://<gateway-url>/health`
- `GET https://<gateway-url>/openapi.yaml`
- `GET https://<gateway-url>/api/stores/store-1/products`
- `GET https://<vercel-url>/?api=https://<gateway-url>` → click **Run Setup → Reserve → Checkout**
