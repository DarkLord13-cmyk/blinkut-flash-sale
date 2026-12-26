package com.blinkut.checkout;

import com.blinkut.common.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;

@RestController
public class CheckoutController {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final CheckoutSagaService saga;
    private final ServiceHttpClient http;
    private final BlinkutConfig config;
    private final RedMetrics metrics;
    private final JsonLogger logger;
    private final ExecutorService paymentExecutor = new ThreadPoolExecutor(
            2, 4, 60L, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(256),
            r -> {
                Thread t = new Thread(r, "blinkut-payment-init");
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.CallerRunsPolicy()
    );

    public CheckoutController(CheckoutSagaService saga, ServiceHttpClient http, BlinkutConfig config,
                              RedMetrics metrics, JsonLogger logger) {
        this.saga = saga;
        this.http = http;
        this.config = config;
        this.metrics = metrics;
        this.logger = logger;
    }

    private void requireServiceAuth(HttpServletRequest req) {
        if (!config.enforceServiceAuth) return;
        AuthUtil.VerifyResult v = AuthUtil.verifyServiceToken(req.getHeader("X-Service-Token"), config.serviceAuthSecret, 300);
        if (!v.valid()) throw new ApiException(HttpStatus.FORBIDDEN, "Service auth failed: " + v.error(), "INVALID_SERVICE_TOKEN");
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "ok", "service", "checkout-service");
    }

    @PostMapping("/internal/checkout")
    public ResponseEntity<Map<String, Object>> checkout(@RequestBody Map<String, Object> body, HttpServletRequest req) throws Exception {
        requireServiceAuth(req);
        String cid = String.valueOf(req.getAttribute("correlation_id"));
        String idemKey = req.getHeader("Idempotency-Key");
        if (idemKey == null || idemKey.isBlank()) {
            throw new ApiException(400, "Idempotency-Key header is required", "MISSING_IDEMPOTENCY_KEY");
        }
        String resId = String.valueOf(body.getOrDefault("reservation_id", ""));
        String userId = String.valueOf(body.getOrDefault("user_id", "anon"));
        if (resId.isBlank()) {
            throw new ApiException(400, "reservation_id is required", "MISSING_RESERVATION_ID");
        }
        String reqHash = CheckoutSagaService.sha256(MAPPER.writeValueAsString(Map.of("reservation_id", resId)));

        Map<String, Object> prev = saga.findIdempotencyKey(idemKey);
        if (prev != null) {
            if (!reqHash.equals(prev.get("request_hash"))) {
                throw new ApiException(409, "Idempotency-Key already used with a different payload", "IDEMPOTENCY_CONFLICT");
            }
            metrics.incCounter("checkout_idempotent_replays_total", Map.of(), 1);
            Map<String, Object> cached = MAPPER.readValue(String.valueOf(prev.get("response_body")), new TypeReference<>() {});
            return ResponseEntity.status(((Number) prev.get("response_code")).intValue())
                    .header("X-Idempotent-Replay", "true")
                    .body(cached);
        }

        // Verify reservation with Inventory Service
        String url = config.inventoryUrl + "/internal/reservations/" + URLEncoder.encode(resId, StandardCharsets.UTF_8);
        HttpResponse<String> rResp = http.get(url, cid, 3000);
        if (rResp.statusCode() == 404) throw new ApiException(404, "Reservation not found", "RESERVATION_NOT_FOUND");
        if (rResp.statusCode() >= 400) throw new ApiException(502, "Inventory verification failed", "INVENTORY_ERROR");

        Map<String, Object> reservation = MAPPER.readValue(rResp.body(), new TypeReference<>() {});
        String status = String.valueOf(reservation.get("status"));
        if (!"RESERVED".equals(status)) {
            throw new ApiException(409, "Reservation is not active (status=" + status + ")", "RESERVATION_" + status);
        }
        if (Instant.parse(String.valueOf(reservation.get("expires_at"))).isBefore(Instant.now())) {
            http.postJson(config.inventoryUrl + "/internal/release",
                    MAPPER.writeValueAsString(Map.of("reservation_id", resId, "reason", "EXPIRED")),
                    cid, 2500, Map.of());
            throw new ApiException(409, "Reservation has expired", "RESERVATION_EXPIRED");
        }

        String storeId = String.valueOf(reservation.get("store_id"));
        String productId = String.valueOf(reservation.get("product_id"));
        int qty = ((Number) reservation.get("qty")).intValue();
        int unitPrice = reservation.get("price_paise") instanceof Number n ? n.intValue() : 99900;
        String orderId = "ord_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        Map<String, Object> created = saga.createOrder(idemKey, reqHash, orderId, resId, userId, storeId, productId, qty, unitPrice * qty, cid);
        if (!Boolean.TRUE.equals(created.get("ok"))) {
            throw new ApiException(409, String.valueOf(created.get("reason")), String.valueOf(created.get("reason")));
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> respBody = (Map<String, Object>) created.get("body");
        if (Boolean.TRUE.equals(created.get("idempotent"))) {
            return ResponseEntity.status((Integer) created.get("code"))
                    .header("X-Idempotent-Replay", "true").body(respBody);
        }

        // Bounded async payment initiation with retry backoff (avoids ForkJoinPool saturation)
        paymentExecutor.submit(() -> initiatePaymentWithRetry(orderId, unitPrice * qty, cid));

        metrics.incCounter("checkout_orders_created_total", Map.of(), 1);
        logger.info("checkout_order_created", Map.of("correlation_id", cid, "order_id", orderId, "reservation_id", resId));
        saga.flushOutbox();
        return ResponseEntity.status(201).body(respBody);
    }

    @PostMapping("/internal/payments/webhook")
    public ResponseEntity<Map<String, Object>> webhook(@RequestBody String rawBody, HttpServletRequest req) throws Exception {
        String cid = String.valueOf(req.getAttribute("correlation_id"));
        String sigHeader = req.getHeader("X-Signature");
        WebhookSigner.VerificationResult vr = WebhookSigner.verify(sigHeader, rawBody,
                config.paymentWebhookSecret, config.webhookToleranceSeconds);
        if (!vr.valid()) {
            metrics.incCounter("webhook_signature_failures_total", Map.of(), 1);
            logger.warn("webhook_signature_invalid", Map.of("correlation_id", cid, "error", vr.error()));
            throw new ApiException(401, vr.error(), "INVALID_WEBHOOK_SIGNATURE");
        }

        Map<String, Object> payload = MAPPER.readValue(rawBody, new TypeReference<>() {});
        String orderId = payload.get("order_id") == null ? null : String.valueOf(payload.get("order_id"));
        if (orderId == null || orderId.isBlank()) {
            throw new ApiException(400, "order_id missing from webhook payload", "BAD_REQUEST");
        }
        String eventId = payload.get("event_id") != null ? String.valueOf(payload.get("event_id")) : null;
        String rawStatus = String.valueOf(payload.getOrDefault("event_type", payload.getOrDefault("status", ""))).toLowerCase();

        String outcome;
        if (rawStatus.contains("succeed") || rawStatus.contains("paid") || rawStatus.contains("confirm") || "ok".equals(rawStatus)) {
            outcome = "CONFIRMED";
        } else if (rawStatus.contains("fail") || rawStatus.contains("cancel") || rawStatus.contains("declin") || rawStatus.contains("timeout")) {
            outcome = "FAILED";
        } else {
            return ResponseEntity.ok(Map.of("ok", true, "ignored", true, "reason", "Unhandled event_type: " + rawStatus));
        }

        String paymentRef = payload.get("payment_ref") == null ? null : String.valueOf(payload.get("payment_ref"));
        String reason = payload.get("reason") == null ? null : String.valueOf(payload.get("reason"));
        Map<String, Object> res = saga.recordWebhook(eventId, orderId, outcome, paymentRef, reason, cid);
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            throw new ApiException(404, "Order not found for webhook", "ORDER_NOT_FOUND");
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> ord = (Map<String, Object>) res.get("order");
        if (Boolean.TRUE.equals(res.get("duplicate"))) {
            metrics.incCounter("webhook_duplicates_total", Map.of(), 1);
            return ResponseEntity.ok(Map.of("ok", true, "duplicate", true, "order_id", orderId, "status", ord.get("status")));
        }

        // Saga Step 3: confirm or compensate (release) inventory
        String invPath = "CONFIRMED".equals(outcome) ? "/internal/confirm" : "/internal/release";
        HttpResponse<String> invResp = http.postJson(config.inventoryUrl + invPath,
                MAPPER.writeValueAsString(Map.of(
                        "reservation_id", ord.get("reservation_id"),
                        "reason", "CONFIRMED".equals(outcome) ? "PAYMENT_CONFIRMED" : (reason != null ? reason : "PAYMENT_FAILED")
                )), String.valueOf(ord.get("correlation_id")), 3000, Map.of());

        if (invResp.statusCode() >= 400) {
            logger.error("saga_inventory_step_failed", Map.of("order_id", orderId, "status", invResp.statusCode()));
            metrics.incCounter("saga_errors_total", Map.of("step", outcome), 1);
        } else if ("CONFIRMED".equals(outcome)) {
            metrics.incCounter("orders_confirmed_total", Map.of(), 1);
        } else {
            metrics.incCounter("saga_compensations_total", Map.of("reason", "PAYMENT_FAILED"), 1);
        }

        saga.flushOutbox();
        logger.info("webhook_processed", Map.of("correlation_id", cid, "order_id", orderId, "outcome", outcome));
        return ResponseEntity.ok(Map.of("ok", true, "duplicate", false, "order_id", orderId, "status", ord.get("status")));
    }

    @GetMapping("/internal/orders/{id}")
    public ResponseEntity<?> getOrder(@PathVariable String id) {
        Map<String, Object> ord = saga.getOrder(id);
        return ord == null ? ResponseEntity.status(404).body(Map.of("error", "Order not found")) : ResponseEntity.ok(ord);
    }

    private void initiatePaymentWithRetry(String orderId, int amountPaise, String cid) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpResponse<String> resp = http.postJson(config.mockPaymentUrl + "/internal/charges",
                        MAPPER.writeValueAsString(Map.of(
                                "order_id", orderId,
                                "amount_paise", amountPaise,
                                "idempotency_key", "chg_" + orderId)),
                        cid, 2500, Map.of());
                if (resp.statusCode() < 500) return;
                throw new IllegalStateException("HTTP " + resp.statusCode());
            } catch (Exception e) {
                logger.warn("payment_initiate_retry", Map.of(
                        "correlation_id", cid, "order_id", orderId, "attempt", attempt, "error", e.getMessage()));
                if (attempt < 3) {
                    try { Thread.sleep(100L * attempt); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
        metrics.incCounter("payment_initiate_errors_total", Map.of(), 1);
    }
}
