package com.blinkut.common;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * HS256 JWT signing/verification for client auth and HMAC token signing/verification
 * for internal service-to-service authentication.
 */
public final class AuthUtil {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Base64.Encoder B64 = Base64.getUrlEncoder().withoutPadding();
    private static final Base64.Decoder B64D = Base64.getUrlDecoder();

    private AuthUtil() {}

    public static String signJwt(String subject, String secret, long ttlSeconds) {
        long now = Instant.now().getEpochSecond();
        Map<String, Object> header = Map.of("alg", "HS256", "typ", "JWT");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sub", subject);
        payload.put("id", subject);
        payload.put("role", "customer");
        payload.put("iat", now);
        payload.put("exp", now + ttlSeconds);
        try {
            String h = B64.encodeToString(MAPPER.writeValueAsBytes(header));
            String p = B64.encodeToString(MAPPER.writeValueAsBytes(payload));
            String signingInput = h + "." + p;
            String sig = B64.encodeToString(hmacSha256(signingInput, secret));
            return signingInput + "." + sig;
        } catch (Exception e) {
            throw new IllegalStateException("Failed to sign JWT", e);
        }
    }

    public static VerifyResult verifyJwt(String token, String secret) {
        if (token == null || token.isBlank()) {
            return VerifyResult.fail("Missing token");
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return VerifyResult.fail("Malformed token");
        }
        try {
            byte[] expected = B64.encodeToString(hmacSha256(parts[0] + "." + parts[1], secret))
                    .getBytes(StandardCharsets.UTF_8);
            byte[] actual = parts[2].getBytes(StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(expected, actual)) {
                return VerifyResult.fail("Invalid signature");
            }
            Map<String, Object> claims = MAPPER.readValue(B64D.decode(parts[1]), new TypeReference<>() {});
            Object expObj = claims.get("exp");
            if (expObj instanceof Number n && n.longValue() < Instant.now().getEpochSecond()) {
                return VerifyResult.fail("Token expired");
            }
            String sub = String.valueOf(claims.getOrDefault("sub", claims.getOrDefault("id", "user")));
            return VerifyResult.ok(sub, claims);
        } catch (Exception e) {
            return VerifyResult.fail("Invalid token");
        }
    }

    public static String signServiceToken(String serviceName, String secret) {
        long ts = Instant.now().getEpochSecond();
        String sigHex = toHex(hmacSha256(serviceName + "." + ts, secret));
        return serviceName + "." + ts + "." + sigHex;
    }

    public static VerifyResult verifyServiceToken(String token, String secret, long toleranceSeconds) {
        if (token == null || token.isBlank()) {
            return VerifyResult.fail("Missing service token");
        }
        String[] parts = token.split("\\.");
        if (parts.length != 3) {
            return VerifyResult.fail("Malformed service token");
        }
        try {
            long ts = Long.parseLong(parts[1]);
            if (Math.abs(Instant.now().getEpochSecond() - ts) > toleranceSeconds) {
                return VerifyResult.fail("Service token expired");
            }
            String expected = toHex(hmacSha256(parts[0] + "." + parts[1], secret));
            if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                    parts[2].toLowerCase().getBytes(StandardCharsets.UTF_8))) {
                return VerifyResult.fail("Invalid service signature");
            }
            return VerifyResult.ok(parts[0], Map.of("service", parts[0]));
        } catch (Exception e) {
            return VerifyResult.fail("Invalid service token");
        }
    }

    public static byte[] hmacSha256(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 failure", e);
        }
    }

    public static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    public record VerifyResult(boolean valid, String subject, Map<String, Object> claims, String error) {
        public static VerifyResult ok(String subject, Map<String, Object> claims) {
            return new VerifyResult(true, subject, claims, null);
        }

        public static VerifyResult fail(String error) {
            return new VerifyResult(false, null, Map.of(), error);
        }
    }
}
