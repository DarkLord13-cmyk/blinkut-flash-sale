package com.blinkut.checkout;

import com.blinkut.common.*;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

@Service
public class CheckoutSagaService {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final OutboxRepository outbox;
    private final EventBroker broker;
    private final ServiceHttpClient http;
    private final BlinkutConfig config;
    private final RedMetrics metrics;
    private final JsonLogger logger;

    public CheckoutSagaService(JdbcTemplate jdbc, OutboxRepository outbox, EventBroker broker,
                               ServiceHttpClient http, BlinkutConfig config, RedMetrics metrics, JsonLogger logger) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.broker = broker;
        this.http = http;
        this.config = config;
        this.metrics = metrics;
        this.logger = logger;
    }

    public static String sha256(String input) {
        try {
            return AuthUtil.toHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public Map<String, Object> findIdempotencyKey(String key) {
        List<Map<String, Object>> list = jdbc.queryForList("SELECT * FROM idempotency_keys WHERE idem_key = ?", key);
        return list.isEmpty() ? null : list.get(0);
    }

    @Transactional
    public Map<String, Object> createOrder(String idemKey, String reqHash, String orderId, String resId,
                                           String userId, String storeId, String productId, int qty, int amountPaise, String cid) {
        List<Map<String, Object>> existingKey = jdbc.queryForList("SELECT * FROM idempotency_keys WHERE idem_key = ? FOR UPDATE", idemKey);
        if (!existingKey.isEmpty()) {
            Map<String, Object> row = existingKey.get(0);
            if (!reqHash.equals(row.get("request_hash"))) {
                return Map.of("ok", false, "reason", "IDEMPOTENCY_CONFLICT");
            }
            try {
                Map<String, Object> body = MAPPER.readValue(String.valueOf(row.get("response_body")), new TypeReference<>() {});
                return Map.of("ok", true, "idempotent", true, "code", ((Number) row.get("response_code")).intValue(), "body", body);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
        List<Map<String, Object>> existingOrd = jdbc.queryForList("SELECT id FROM orders WHERE reservation_id = ?", resId);
        if (!existingOrd.isEmpty()) {
            return Map.of("ok", false, "reason", "ALREADY_CHECKED_OUT");
        }

        String now = TimeUtil.nowIso();
        jdbc.update("""
                INSERT INTO orders (id, reservation_id, user_id, store_id, product_id, qty, amount_paise, status, correlation_id, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, 'PENDING_PAYMENT', ?, ?, ?)
                """, orderId, resId, userId, storeId, productId, qty, amountPaise, cid, now, now);

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", orderId);
        body.put("order_id", orderId);
        body.put("reservation_id", resId);
        body.put("store_id", storeId);
        body.put("product_id", productId);
        body.put("qty", qty);
        body.put("amount_paise", amountPaise);
        body.put("status", "PENDING_PAYMENT");
        body.put("created_at", now);

        try {
            jdbc.update("""
                    INSERT INTO idempotency_keys (idem_key, endpoint, request_hash, response_code, response_body, created_at)
                    VALUES (?, 'POST /api/checkout', ?, 201, ?, ?)
                    """, idemKey, reqHash, MAPPER.writeValueAsString(body), now);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }

        outbox.insert(EventEnvelope.of(EventTypes.ORDER_CREATED, storeId, productId, 0, cid, "checkout-service", body));
        return Map.of("ok", true, "idempotent", false, "code", 201, "body", body);
    }

    @Transactional
    public Map<String, Object> recordWebhook(String eventId, String orderId, String outcome, String paymentRef, String reason, String cid) {
        String now = TimeUtil.nowIso();
        if (eventId != null && !eventId.isBlank()) {
            List<Map<String, Object>> dup = jdbc.queryForList("SELECT order_id FROM webhook_dedup WHERE event_id = ?", eventId);
            if (!dup.isEmpty()) {
                return Map.of("ok", true, "duplicate", true, "order", getOrder(String.valueOf(dup.get(0).get("order_id"))));
            }
        }
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM orders WHERE id = ? FOR UPDATE", orderId);
        if (rows.isEmpty()) return Map.of("ok", false, "reason", "ORDER_NOT_FOUND");
        Map<String, Object> order = new LinkedHashMap<>(rows.get(0));

        if (eventId != null && !eventId.isBlank()) {
            jdbc.update("INSERT INTO webhook_dedup (event_id, order_id, received_at) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
                    eventId, orderId, now);
        }
        String currentStatus = String.valueOf(order.get("status"));
        if (!"PENDING_PAYMENT".equals(currentStatus)) {
            return Map.of("ok", true, "duplicate", true, "order", order);
        }

        jdbc.update("""
                UPDATE orders SET status = ?, payment_ref = COALESCE(?, payment_ref), failure_reason = ?, updated_at = ?
                WHERE id = ?
                """, outcome, paymentRef, reason, now, orderId);

        Map<String, Object> updated = getOrder(orderId);
        Map<String, Object> payload = new LinkedHashMap<>(updated);
        payload.put("order_id", orderId);
        payload.put("sold_at", now);

        String evtType = "CONFIRMED".equals(outcome) ? EventTypes.ORDER_CONFIRMED : EventTypes.ORDER_FAILED;
        String effCid = cid != null && !cid.isBlank() ? cid : String.valueOf(updated.get("correlation_id"));
        outbox.insert(EventEnvelope.of(evtType, String.valueOf(updated.get("store_id")),
                String.valueOf(updated.get("product_id")), 0, effCid, "checkout-service", payload));

        return Map.of("ok", true, "duplicate", false, "order", updated);
    }

    public Map<String, Object> getOrder(String id) {
        List<Map<String, Object>> list = jdbc.queryForList("SELECT * FROM orders WHERE id = ?", id);
        return list.isEmpty() ? null : new LinkedHashMap<>(list.get(0));
    }

    @Scheduled(fixedDelay = 80)
    @Transactional
    public synchronized void flushOutbox() {
        boolean skipLocked = "postgres".equalsIgnoreCase(config.storageMode);
        for (OutboxRepository.OutboxRow row : outbox.fetchUnpublishedByPrefix("order.", 100, skipLocked)) {
            try {
                broker.publish(EventTypes.STREAM_EVENTS, outbox.parse(row.payload()));
                outbox.markPublished(row.id(), TimeUtil.nowIso());
                metrics.incCounter("outbox_published_total", Map.of("event_type", row.eventType()), 1);
            } catch (Exception e) {
                outbox.markAttempt(row.id());
                logger.error("outbox_publish_failed", Map.of("event_id", row.eventId(), "error", e.getMessage()));
            }
        }
    }

    @Scheduled(fixedDelay = 3000)
    public void reapTimedOutOrders() {
        String cutoff = TimeUtil.formatIso(Instant.now().minusSeconds(config.paymentTimeoutSeconds));
        List<Map<String, Object>> stale = jdbc.queryForList(
                "SELECT * FROM orders WHERE status = 'PENDING_PAYMENT' AND created_at <= ? LIMIT 100", cutoff);
        for (Map<String, Object> ord : stale) {
            String oid = String.valueOf(ord.get("id"));
            String resId = String.valueOf(ord.get("reservation_id"));
            String cid = String.valueOf(ord.get("correlation_id"));
            Map<String, Object> r = recordWebhook("timeout_" + oid, oid, "FAILED", null, "PAYMENT_TIMEOUT", cid);
            if (Boolean.TRUE.equals(r.get("ok")) && !Boolean.TRUE.equals(r.get("duplicate"))) {
                try {
                    http.postJson(config.inventoryUrl + "/internal/release",
                            MAPPER.writeValueAsString(Map.of("reservation_id", resId, "reason", "PAYMENT_TIMEOUT")),
                            cid, 3000, Map.of());
                    metrics.incCounter("saga_compensations_total", Map.of("reason", "PAYMENT_TIMEOUT"), 1);
                } catch (Exception e) {
                    logger.error("timeout_compensation_failed", Map.of("order_id", oid, "error", e.getMessage()));
                }
            }
        }
    }
}
