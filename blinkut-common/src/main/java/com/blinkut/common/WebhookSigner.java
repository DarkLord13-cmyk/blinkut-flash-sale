package com.blinkut.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Exact payment webhook signature implementation:
 *   X-Signature: t=<unix seconds>,v1=<hex HMAC-SHA256(secret, "<t>.<raw body>")>
 */
public final class WebhookSigner {
    private WebhookSigner() {}

    public static String sign(String rawBody, String secret) {
        return sign(rawBody, secret, Instant.now().getEpochSecond());
    }

    public static String sign(String rawBody, String secret, long unixSeconds) {
        String hex = AuthUtil.toHex(AuthUtil.hmacSha256(unixSeconds + "." + rawBody, secret));
        return "t=" + unixSeconds + ",v1=" + hex;
    }

    public static VerificationResult verify(String headerValue, String rawBody, String secret, long toleranceSeconds) {
        if (headerValue == null || headerValue.isBlank()) {
            return VerificationResult.fail("Missing X-Signature header");
        }
        Map<String, String> parts = new HashMap<>();
        for (String seg : headerValue.split(",")) {
            int eq = seg.indexOf('=');
            if (eq > 0) {
                parts.put(seg.substring(0, eq).trim(), seg.substring(eq + 1).trim());
            }
        }
        String tStr = parts.get("t");
        String v1 = parts.get("v1");
        if (tStr == null || v1 == null || tStr.isBlank() || v1.isBlank()) {
            return VerificationResult.fail("Malformed X-Signature header (expected t=...,v1=...)");
        }
        long ts;
        try {
            ts = Long.parseLong(tStr);
        } catch (NumberFormatException e) {
            return VerificationResult.fail("Invalid webhook timestamp");
        }
        if (toleranceSeconds > 0 && Math.abs(Instant.now().getEpochSecond() - ts) > toleranceSeconds) {
            return VerificationResult.fail("Webhook timestamp outside replay tolerance window");
        }
        if (!v1.matches("^[0-9a-fA-F]{64}$")) {
            return VerificationResult.fail("Invalid signature encoding");
        }
        String expected = AuthUtil.toHex(AuthUtil.hmacSha256(tStr + "." + rawBody, secret));
        boolean eq = MessageDigest.isEqual(
                expected.toLowerCase().getBytes(StandardCharsets.UTF_8),
                v1.toLowerCase().getBytes(StandardCharsets.UTF_8)
        );
        return eq ? VerificationResult.ok(ts) : VerificationResult.fail("Webhook signature mismatch");
    }

    public record VerificationResult(boolean valid, long timestamp, String error) {
        public static VerificationResult ok(long ts) {
            return new VerificationResult(true, ts, null);
        }
        public static VerificationResult fail(String err) {
            return new VerificationResult(false, 0, err);
        }
    }
}
