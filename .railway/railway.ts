import {
  defineRailway,
  github,
  postgres,
  preserve,
  project,
  redis,
  service,
} from "railway/iac";

/**
 * Official Railway Infrastructure as Code (IaC) for Blinkut Flash Sale.
 *
 * Replaces deprecated Config-as-Code TOML files (`railway.toml`).
 *
 * Manage with Railway CLI:
 *   cd .railway && npm install
 *   npx @railway/cli@latest login
 *   npx @railway/cli@latest link --project 58101bde-49fe-4f4d-a9a5-cd35ff669ea8
 *   npx @railway/cli@latest config plan
 *   npx @railway/cli@latest config apply
 *
 * Matches the live 5-service Railway Trial topology:
 *   Postgres + Redis + inventory (:3002) + checkout-workers (:3003/:3004/:3005)
 *   + gateway-edge (:3000/:3001/:3006, public domain)
 */
export default defineRailway(() => {
  const repo = "DarkLord13-cmyk/blinkut-flash-sale";

  const db = postgres("Postgres");
  const cache = redis("Redis");

  const commonEnv = {
    STORAGE_MODE: "postgres",
    BROKER_MODE: "redis",
    DATABASE_URL: db.env.DATABASE_URL,
    SPRING_DATA_REDIS_URL: cache.env.REDIS_URL,
    ENABLE_EVAL_HOOKS: "true",
    PAYMENT_WEBHOOK_SECRET: "whsec_aiopen_r2_test",
    // Preserves existing secret values already configured in Railway (never committed to Git).
    JWT_SECRET: preserve(),
    SERVICE_AUTH_SECRET: preserve(),
  };

  const inventory = service("inventory", {
    source: github(repo, { branch: "main" }),
    build: {
      builder: "DOCKERFILE",
      dockerfilePath: "Dockerfile",
    },
    deploy: {
      healthcheckPath: "/health",
      healthcheckTimeout: 120,
      restartPolicyType: "ON_FAILURE",
      restartPolicyMaxRetries: 5,
    },
    env: {
      ...commonEnv,
      SERVICE: "inventory-service",
      INVENTORY_PORT: "3002",
    },
  });

  const checkoutWorkers = service("checkout-workers", {
    source: github(repo, { branch: "main" }),
    build: {
      builder: "DOCKERFILE",
      dockerfilePath: "Dockerfile.group",
    },
    // Multi-port container (3003/3004/3005): omit single-port healthcheckPath.
    deploy: {
      restartPolicyType: "ON_FAILURE",
      restartPolicyMaxRetries: 5,
    },
    env: {
      ...commonEnv,
      GROUP: "checkout-workers",
      CHECKOUT_PORT: "3003",
      NOTIFICATION_PORT: "3004",
      MOCK_PAYMENT_PORT: "3005",
      CHECKOUT_URL: "http://127.0.0.1:3003",
      NOTIFICATION_URL: "http://127.0.0.1:3004",
      MOCK_PAYMENT_URL: "http://127.0.0.1:3005",
      INVENTORY_URL: "http://inventory.railway.internal:3002",
      GATEWAY_URL: "http://gateway-edge.railway.internal:3000",
    },
  });

  const gatewayEdge = service("gateway-edge", {
    source: github(repo, { branch: "main" }),
    build: {
      builder: "DOCKERFILE",
      dockerfilePath: "Dockerfile.group",
    },
    deploy: {
      healthcheckPath: "/health",
      healthcheckTimeout: 120,
      restartPolicyType: "ON_FAILURE",
      restartPolicyMaxRetries: 5,
    },
    // Railway-managed *.up.railway.app domain belongs under networking.serviceDomains
    // (the `domains:` shorthand maps to customDomains).
    networking: {
      serviceDomains: {
        "gateway-edge-production.up.railway.app": {
          port: 3000,
        },
      },
    },
    env: {
      ...commonEnv,
      GROUP: "gateway-edge",
      GATEWAY_PORT: "3000",
      CATALOG_PORT: "3001",
      AI_OPS_PORT: "3006",
      CATALOG_URL: "http://127.0.0.1:3001",
      AI_OPS_URL: "http://127.0.0.1:3006",
      GATEWAY_URL: "http://127.0.0.1:3000",
      INVENTORY_URL: "http://inventory.railway.internal:3002",
      CHECKOUT_URL: "http://checkout-workers.railway.internal:3003",
      NOTIFICATION_URL: "http://checkout-workers.railway.internal:3004",
      MOCK_PAYMENT_URL: "http://checkout-workers.railway.internal:3005",
    },
  });

  return project("blinkut-flash-sale", {
    id: "58101bde-49fe-4f4d-a9a5-cd35ff669ea8",
    resources: [db, cache, inventory, checkoutWorkers, gatewayEdge],
  });
});
