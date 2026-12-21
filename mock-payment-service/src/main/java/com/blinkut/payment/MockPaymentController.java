package com.blinkut.payment;

import com.blinkut.common.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@RestController
public class MockPaymentController {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newHttpClient();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(4);
    private final ConcurrentHashMap<String, Map<String, Object>> charges = new ConcurrentHashMap<>();
    private final BlinkutConfig config;
    private final RedMetrics metrics;
    private final JsonLogger logger;

    private final AtomicBoolean autoWebhook;
    private final AtomicLong delayMs;
    private volatile double failRate;
    private volatile double dropRate;

    public MockPaymentController(BlinkutConfig config, RedMetrics metrics, JsonLogger logger) {
        this.config = config;
        this.metrics = metrics;
        this.logger = logger;
        this.autoWebhook = new AtomicBoolean(config.mockPaymentAutoWebhook);
        this.delayMs = new AtomicLong(config.mockPaymentDelayMs);
        this.failRate = config.mockPaymentFailRate;
        this.dropRate = config.mockPaymentDropRate;
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "ok", "service", "mock-payment-service", "charges_count", charges.size(),
                "config", Map.of("autoWebhook", autoWebhook.get(), "delayMs", delayMs.get(),
                        "failRate", failRate, "webhookDropRate", dropRate));
    }

    @PostMapping("/internal/config")
    public Map<String, Object> configure(@RequestBody Map<String, Object> body) {
        if (body.get("autoWebhook") instanceof Boolean b) autoWebhook.set(b);
        if (body.get("delayMs") instanceof Number n) delayMs.set(Math.max(0, n.longValue()));
        if (body.get("failRate") instanceof Number n) failRate = Math.min(1.0, Math.max(0.0, n.doubleValue()));
        if (body.get("webhookDropRate") instanceof Number n) dropRate = Math.min(1.0, Math.max(0.0, n.doubleValue()));
        return Map.of("ok", true, "autoWebhook", autoWebhook.get(), "delayMs", delayMs.get());
    }

    @PostMapping("/internal/charges")
    public ResponseEntity<Map<String, Object>> createCharge(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        String orderId = String.valueOf(body.getOrDefault("order_id", ""));
        if (orderId.isBlank()) throw new ApiException(400, "order_id is required", "BAD_REQUEST");
        String idemKey = body.get("idempotency_key") == null ? null : String.valueOf(body.get("idempotency_key"));
        if (idemKey != null && charges.containsKey(idemKey)) {
            Map<String, Object> existing = new LinkedHashMap<>(charges.get(idemKey));
            existing.put("idempotent", true);
            return ResponseEntity.ok(existing);
        }
        String paymentRef = "pay_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14);
        Map<String, Object> charge = Map.of(
                "payment_ref", paymentRef,
                "order_id", orderId,
                "amount_paise", body.getOrDefault("amount_paise", 99900),
                "status", "PROCESSING",
                "created_at", Instant.now().toString()
        );
        if (idemKey != null) charges.put(idemKey, charge);
        metrics.incCounter("payment_charges_created_total", Map.of(), 1);
        String cid = String.valueOf(req.getAttribute("correlation_id"));

        if (autoWebhook.get() && Math.random() >= dropRate) {
            boolean fail = Math.random() < failRate;
            String evtType = fail ? "payment.failed" : "payment.succeeded";
            String reason = fail ? "MOCK_GATEWAY_DECLINED" : null;
            scheduler.schedule(() -> deliverWebhook(orderId, paymentRef, evtType, reason, cid, 1),
                    delayMs.get(), TimeUnit.MILLISECONDS);
        }
        return ResponseEntity.status(202).body(charge);
    }

    @PostMapping("/internal/trigger-webhook")
    public Map<String, Object> manual(@RequestBody Map<String, Object> body, HttpServletRequest req) {
        String orderId = String.valueOf(body.getOrDefault("order_id", ""));
        String outcome = String.valueOf(body.getOrDefault("outcome", "payment.succeeded"));
        String reason = body.get("reason") == null ? null : String.valueOf(body.get("reason"));
        return deliverWebhook(orderId, "pay_manual", outcome, reason, String.valueOf(req.getAttribute("correlation_id")), 1);
    }

    private Map<String, Object> deliverWebhook(String orderId, String paymentRef, String eventType, String reason, String cid, int attempt) {
        String eventId = "pevt_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("event_id", eventId);
            payload.put("event_type", eventType);
            payload.put("order_id", orderId);
            payload.put("payment_ref", paymentRef);
            payload.put("status", "payment.succeeded".equals(eventType) ? "CONFIRMED" : "FAILED");
            payload.put("reason", reason);
            payload.put("occurred_at", Instant.now().toString());
            String rawBody = MAPPER.writeValueAsString(payload);
            String sig = WebhookSigner.sign(rawBody, config.paymentWebhookSecret);

            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(config.gatewayUrl + "/api/payments/webhook"))
                    .header("Content-Type", "application/json")
                    .header("X-Signature", sig)
                    .header("X-Correlation-Id", cid == null ? eventId : cid)
                    .POST(HttpRequest.BodyPublishers.ofString(rawBody))
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            metrics.incCounter("payment_webhooks_sent_total", Map.of("event_type", eventType, "status", String.valueOf(resp.statusCode())), 1);
            logger.info("payment_webhook_delivered", Map.of("order_id", orderId, "event_type", eventType, "status", resp.statusCode(), "attempt", attempt));
            if (resp.statusCode() >= 400 && attempt < 3) {
                scheduler.schedule(() -> deliverWebhook(orderId, paymentRef, eventType, reason, cid, attempt + 1),
                        250L * attempt, TimeUnit.MILLISECONDS);
            }
            return Map.of("ok", resp.statusCode() < 400, "status", resp.statusCode(), "event_id", eventId);
        } catch (Exception e) {
            if (attempt < 3) {
                scheduler.schedule(() -> deliverWebhook(orderId, paymentRef, eventType, reason, cid, attempt + 1),
                        250L * attempt, TimeUnit.MILLISECONDS);
            }
            return Map.of("ok", false, "error", e.getMessage());
        }
    }
}
