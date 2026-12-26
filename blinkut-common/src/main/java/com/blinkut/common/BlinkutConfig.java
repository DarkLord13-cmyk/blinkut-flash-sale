package com.blinkut.common;

import org.springframework.stereotype.Component;

import java.nio.file.Path;

@Component
public class BlinkutConfig {
    public final String storageMode = env("STORAGE_MODE", "h2").toLowerCase();
    public final String brokerMode = env("BROKER_MODE", "local").toLowerCase();
    public final String dataDir = Path.of(env("DATA_DIR", "data")).toAbsolutePath().toString();
    public final String logDir = Path.of(env("LOG_DIR", dataDir + "/logs")).toAbsolutePath().toString();

    public final String catalogUrl = env("CATALOG_URL", "http://127.0.0.1:3001");
    public final String inventoryUrl = env("INVENTORY_URL", "http://127.0.0.1:3002");
    public final String checkoutUrl = env("CHECKOUT_URL", "http://127.0.0.1:3003");
    public final String notificationUrl = env("NOTIFICATION_URL", "http://127.0.0.1:3004");
    public final String mockPaymentUrl = env("MOCK_PAYMENT_URL", "http://127.0.0.1:3005");
    public final String aiOpsUrl = env("AI_OPS_URL", "http://127.0.0.1:3006");
    public final String gatewayUrl = env("GATEWAY_URL", "http://127.0.0.1:3000");

    public final boolean enableEvalHooks = envBool("ENABLE_EVAL_HOOKS", true);
    public final boolean requireClientAuth = envBool("REQUIRE_CLIENT_AUTH", true);
    public final boolean enforceServiceAuth = envBool("ENFORCE_SERVICE_AUTH", true);

    public final String jwtSecret = env("JWT_SECRET", "blinkut_jwt_dev_secret_change_in_prod");
    public final String serviceAuthSecret = env("SERVICE_AUTH_SECRET", "blinkut_internal_svc_secret_change_in_prod");
    public final String paymentWebhookSecret = env("PAYMENT_WEBHOOK_SECRET", "whsec_aiopen_r2_test");
    public final long webhookToleranceSeconds = envLong("WEBHOOK_TOLERANCE_SECONDS", 300);

    public final int dbPoolSize = envInt("DB_POOL_SIZE", 0);
    public final boolean failOnDefaultSecrets = envBool("FAIL_ON_DEFAULT_SECRETS", false);
    public final String appEnv = env("APP_ENV", "dev").toLowerCase();

    public BlinkutConfig() {
        if (failOnDefaultSecrets || "production".equals(appEnv)) {
            if (jwtSecret.contains("change_in_prod") || jwtSecret.length() < 16) {
                throw new IllegalStateException("JWT_SECRET must be set to a strong secret (>=16 chars) in production");
            }
            if (serviceAuthSecret.contains("change_in_prod") || serviceAuthSecret.length() < 16) {
                throw new IllegalStateException("SERVICE_AUTH_SECRET must be set to a strong secret (>=16 chars) in production");
            }
        }
    }

    public final int reservationTtlSeconds = envInt("RESERVATION_TTL_SECONDS", 60);
    public final int paymentTimeoutSeconds = envInt("PAYMENT_TIMEOUT_SECONDS", 120);
    public final long catalogCacheTtlMs = envLong("CATALOG_CACHE_TTL_MS", 3000);
    public final int consumerMaxRetries = envInt("CONSUMER_MAX_RETRIES", 3);

    public final int rateLimitRps = envInt("RATE_LIMIT_RPS", 2000);
    public final int rateLimitBurst = envInt("RATE_LIMIT_BURST", 1000);
    public final int maxInflightReserves = envInt("MAX_INFLIGHT_RESERVES", 500);
    public final boolean waitingRoomEnabled = envBool("WAITING_ROOM_ENABLED", false);
    public final int waitingRoomAdmitPerSec = envInt("WAITING_ROOM_ADMIT_PER_SEC", 250);
    public final int circuitBreakerTimeoutMs = envInt("CIRCUIT_BREAKER_TIMEOUT_MS", 800);
    public final int circuitBreakerThreshold = envInt("CIRCUIT_BREAKER_THRESHOLD", 5);
    public final long circuitBreakerResetMs = envLong("CIRCUIT_BREAKER_RESET_MS", 5000);

    public final boolean mockPaymentAutoWebhook = envBool("MOCK_PAYMENT_AUTO_WEBHOOK", true);
    public final long mockPaymentDelayMs = envLong("MOCK_PAYMENT_DELAY_MS", 80);
    public final double mockPaymentFailRate = envDouble("MOCK_PAYMENT_FAIL_RATE", 0.0);
    public final double mockPaymentDropRate = envDouble("MOCK_PAYMENT_WEBHOOK_DROP_RATE", 0.0);

    public static String env(String key, String fallback) {
        String v = System.getenv(key);
        return (v == null || v.isBlank()) ? fallback : v.trim();
    }

    public static boolean envBool(String key, boolean fallback) {
        String v = System.getenv(key);
        if (v == null || v.isBlank()) return fallback;
        String l = v.trim().toLowerCase();
        return l.equals("1") || l.equals("true") || l.equals("yes") || l.equals("on");
    }

    public static int envInt(String key, int fallback) {
        try {
            String v = System.getenv(key);
            return (v == null || v.isBlank()) ? fallback : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static long envLong(String key, long fallback) {
        try {
            String v = System.getenv(key);
            return (v == null || v.isBlank()) ? fallback : Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    public static double envDouble(String key, double fallback) {
        try {
            String v = System.getenv(key);
            return (v == null || v.isBlank()) ? fallback : Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
