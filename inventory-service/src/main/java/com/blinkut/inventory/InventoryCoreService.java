package com.blinkut.inventory;

import com.blinkut.common.*;
import jakarta.annotation.PostConstruct;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

@Service
public class InventoryCoreService {
    private final JdbcTemplate jdbc;
    private final OutboxRepository outbox;
    private final EventBroker broker;
    private final SchemaInitializer schema;
    private final BlinkutConfig config;
    private final RedMetrics metrics;
    private final JsonLogger logger;

    @org.springframework.beans.factory.annotation.Autowired
    public InventoryCoreService(JdbcTemplate jdbc, OutboxRepository outbox, EventBroker broker,
                                SchemaInitializer schema, BlinkutConfig config, RedMetrics metrics, JsonLogger logger) {
        this.jdbc = jdbc;
        this.outbox = outbox;
        this.broker = broker;
        this.schema = schema;
        this.config = config;
        this.metrics = metrics;
        this.logger = logger;
    }

    public InventoryCoreService(JdbcTemplate jdbc, OutboxRepository outbox, EventBroker broker,
                                SchemaInitializer schema, RedMetrics metrics, JsonLogger logger) {
        this(jdbc, outbox, broker, schema, new BlinkutConfig(), metrics, logger);
    }

    @PostConstruct
    public void init() {
        schema.initSchemaAndSeed();
        broker.ensureGroup(EventTypes.STREAM_EVENTS, "catalog-cg");
        broker.ensureGroup(EventTypes.STREAM_EVENTS, "notification-cg");
    }

    @Transactional
    public Map<String, Object> seedProduct(String storeId, String productId, int stock, String name, int pricePaise, String correlationId) {
        String now = TimeUtil.nowIso();
        jdbc.update("""
                INSERT INTO stores (store_id, name, city, lat, lng, created_at)
                VALUES (?, ?, 'Bengaluru', 12.9716, 77.5946, ?) ON CONFLICT DO NOTHING
                """, storeId, "Store " + storeId, now);

        jdbc.update("""
                UPDATE reservations SET status = 'RELEASED', updated_at = ?
                WHERE store_id = ? AND product_id = ? AND status = 'RESERVED'
                """, now, storeId, productId);

        List<Map<String, Object>> existing = jdbc.queryForList(
                "SELECT product_seq, name, price_paise FROM inventory WHERE store_id = ? AND product_id = ?",
                storeId, productId);

        long nextSeq = existing.isEmpty() ? 1L : ((Number) existing.get(0).get("product_seq")).longValue() + 1L;
        String finalName = (name != null && !name.isBlank()) ? name
                : (existing.isEmpty() ? "Flash Product " + productId : String.valueOf(existing.get(0).get("name")));
        int finalPrice = pricePaise > 0 ? pricePaise
                : (existing.isEmpty() ? 99900 : ((Number) existing.get(0).get("price_paise")).intValue());

        if (existing.isEmpty()) {
            jdbc.update("""
                    INSERT INTO inventory (store_id, product_id, name, price_paise, total_stock, available, reserved, sold, product_seq, version, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, 0, 0, ?, 1, ?)
                    """, storeId, productId, finalName, finalPrice, stock, stock, nextSeq, now);
        } else {
            jdbc.update("""
                    UPDATE inventory SET name = ?, price_paise = ?, total_stock = ?, available = ?, reserved = 0, sold = 0,
                        product_seq = ?, version = version + 1, updated_at = ?
                    WHERE store_id = ? AND product_id = ?
                    """, finalName, finalPrice, stock, stock, nextSeq, now, storeId, productId);
        }

        Map<String, Object> inv = getInventoryItem(storeId, productId);
        outbox.insert(EventEnvelope.of(EventTypes.INVENTORY_SEEDED, storeId, productId, nextSeq,
                correlationId, "inventory-service", inv));
        return inv;
    }

    @Transactional
    public Map<String, Object> reserve(String storeId, String productId, String userId, int qty, int ttlSeconds, String correlationId) {
        Instant instant = Instant.now();
        String now = TimeUtil.formatIso(instant);
        String expiresAt = TimeUtil.formatIso(instant.plusSeconds(ttlSeconds));
        String resId = "res_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);

        // Atomic conditional UPDATE — strictly prevents overselling under any concurrency!
        int updated = jdbc.update("""
                UPDATE inventory
                SET available = available - ?,
                    reserved = reserved + ?,
                    product_seq = product_seq + 1,
                    version = version + 1,
                    updated_at = ?
                WHERE store_id = ? AND product_id = ? AND available >= ?
                """, qty, qty, now, storeId, productId, qty);

        if (updated == 0) {
            List<Map<String, Object>> exists = jdbc.queryForList(
                    "SELECT available FROM inventory WHERE store_id = ? AND product_id = ?", storeId, productId);
            metrics.incCounter("inventory_reserve_rejected_total", Map.of("reason", exists.isEmpty() ? "NOT_FOUND" : "SOLD_OUT"), 1);
            return Map.of(
                    "ok", false,
                    "reason", exists.isEmpty() ? "NOT_FOUND" : "SOLD_OUT",
                    "available", exists.isEmpty() ? 0 : ((Number) exists.get(0).get("available")).intValue()
            );
        }

        jdbc.update("""
                INSERT INTO reservations (reservation_id, store_id, product_id, user_id, qty, status, expires_at, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'RESERVED', ?, ?, ?)
                """, resId, storeId, productId, userId, qty, expiresAt, now, now);

        Map<String, Object> inv = getInventoryItem(storeId, productId);
        Map<String, Object> payload = new LinkedHashMap<>(inv);
        payload.put("reservation_id", resId);
        payload.put("user_id", userId);
        payload.put("qty", qty);
        payload.put("expires_at", expiresAt);

        outbox.insert(EventEnvelope.of(EventTypes.INVENTORY_RESERVED, storeId, productId,
                ((Number) inv.get("product_seq")).longValue(), correlationId, "inventory-service", payload));
        metrics.incCounter("inventory_reserved_total", Map.of("store_id", storeId, "product_id", productId), qty);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("reservation_id", resId);
        result.put("store_id", storeId);
        result.put("product_id", productId);
        result.put("qty", qty);
        result.put("price_paise", inv.get("price_paise"));
        result.put("status", "RESERVED");
        result.put("expires_at", expiresAt);
        result.put("available_remaining", inv.get("available"));
        return result;
    }

    @Transactional
    public Map<String, Object> confirm(String reservationId, String correlationId) {
        String now = TimeUtil.nowIso();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM reservations WHERE reservation_id = ? FOR UPDATE", reservationId);
        if (rows.isEmpty()) return Map.of("ok", false, "reason", "NOT_FOUND");
        Map<String, Object> r = rows.get(0);
        String status = String.valueOf(r.get("status"));
        if ("CONFIRMED".equals(status)) return Map.of("ok", true, "idempotent", true, "reservation", r);
        if (!"RESERVED".equals(status)) return Map.of("ok", false, "reason", "INVALID_STATE_" + status);

        String storeId = String.valueOf(r.get("store_id"));
        String productId = String.valueOf(r.get("product_id"));
        int qty = ((Number) r.get("qty")).intValue();

        jdbc.update("UPDATE reservations SET status = 'CONFIRMED', updated_at = ? WHERE reservation_id = ?", now, reservationId);
        jdbc.update("""
                UPDATE inventory SET reserved = reserved - ?, sold = sold + ?,
                    product_seq = product_seq + 1, version = version + 1, updated_at = ?
                WHERE store_id = ? AND product_id = ? AND reserved >= ?
                """, qty, qty, now, storeId, productId, qty);

        Map<String, Object> inv = getInventoryItem(storeId, productId);
        Map<String, Object> payload = new LinkedHashMap<>(inv);
        payload.put("reservation_id", reservationId);
        payload.put("qty", qty);

        outbox.insert(EventEnvelope.of(EventTypes.INVENTORY_CONFIRMED, storeId, productId,
                ((Number) inv.get("product_seq")).longValue(), correlationId, "inventory-service", payload));
        metrics.incCounter("inventory_confirmed_total", Map.of(), qty);
        return Map.of("ok", true, "idempotent", false, "reservation", getReservation(reservationId));
    }

    @Transactional
    public Map<String, Object> release(String reservationId, String reason, String correlationId) {
        String now = TimeUtil.nowIso();
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM reservations WHERE reservation_id = ? FOR UPDATE", reservationId);
        if (rows.isEmpty()) return Map.of("ok", false, "reason", "NOT_FOUND");
        Map<String, Object> r = rows.get(0);
        String status = String.valueOf(r.get("status"));
        if ("RELEASED".equals(status) || "EXPIRED".equals(status)) {
            return Map.of("ok", true, "idempotent", true, "reservation", r);
        }
        if ("CONFIRMED".equals(status)) return Map.of("ok", false, "reason", "ALREADY_CONFIRMED");

        String storeId = String.valueOf(r.get("store_id"));
        String productId = String.valueOf(r.get("product_id"));
        int qty = ((Number) r.get("qty")).intValue();
        String target = "EXPIRED".equals(reason) ? "EXPIRED" : "RELEASED";

        jdbc.update("UPDATE reservations SET status = ?, updated_at = ? WHERE reservation_id = ?", target, now, reservationId);
        jdbc.update("""
                UPDATE inventory SET reserved = reserved - ?, available = available + ?,
                    product_seq = product_seq + 1, version = version + 1, updated_at = ?
                WHERE store_id = ? AND product_id = ? AND reserved >= ?
                """, qty, qty, now, storeId, productId, qty);

        Map<String, Object> inv = getInventoryItem(storeId, productId);
        Map<String, Object> payload = new LinkedHashMap<>(inv);
        payload.put("reservation_id", reservationId);
        payload.put("qty", qty);
        payload.put("reason", reason);

        outbox.insert(EventEnvelope.of(EventTypes.INVENTORY_RELEASED, storeId, productId,
                ((Number) inv.get("product_seq")).longValue(), correlationId, "inventory-service", payload));
        metrics.incCounter("inventory_released_total", Map.of("reason", reason), qty);
        return Map.of("ok", true, "idempotent", false, "reservation", getReservation(reservationId));
    }

    public Map<String, Object> getInventoryItem(String storeId, String productId) {
        List<Map<String, Object>> list = jdbc.queryForList(
                "SELECT * FROM inventory WHERE store_id = ? AND product_id = ?", storeId, productId);
        return list.isEmpty() ? null : new LinkedHashMap<>(list.get(0));
    }

    public Map<String, Object> getReservation(String reservationId) {
        List<Map<String, Object>> list = jdbc.queryForList("""
                SELECT r.*, i.price_paise FROM reservations r
                LEFT JOIN inventory i ON i.store_id = r.store_id AND i.product_id = r.product_id
                WHERE r.reservation_id = ?
                """, reservationId);
        return list.isEmpty() ? null : new LinkedHashMap<>(list.get(0));
    }

    public Map<String, Object> audit() {
        List<Map<String, Object>> items = jdbc.queryForList("SELECT * FROM inventory ORDER BY store_id, product_id");
        List<Map<String, Object>> violations = items.stream().filter(r -> {
            int avail = ((Number) r.get("available")).intValue();
            int res = ((Number) r.get("reserved")).intValue();
            int sold = ((Number) r.get("sold")).intValue();
            int total = ((Number) r.get("total_stock")).intValue();
            return avail < 0 || res < 0 || sold < 0 || (avail + res + sold != total);
        }).toList();
        return Map.of("items", items, "violations", violations, "oversell_count", violations.size());
    }

    @Scheduled(fixedDelay = 80)
    @Transactional
    public synchronized void flushOutbox() {
        boolean skipLocked = "postgres".equalsIgnoreCase(config.storageMode);
        List<OutboxRepository.OutboxRow> pending = outbox.fetchUnpublishedByPrefix("inventory.", 100, skipLocked);
        for (OutboxRepository.OutboxRow row : pending) {
            try {
                broker.publish(EventTypes.STREAM_EVENTS, outbox.parse(row.payload()));
                outbox.markPublished(row.id(), TimeUtil.nowIso());
                metrics.incCounter("outbox_published_total", Map.of("event_type", row.eventType()), 1);
            } catch (Exception e) {
                outbox.markAttempt(row.id());
                logger.error("outbox_publish_failed", Map.of("event_id", row.eventId(), "error", e.getMessage()));
            }
        }
        metrics.setGauge("outbox_pending_events", outbox.stats().get("pending"), Map.of());
    }

    @Scheduled(fixedDelay = 1000)
    public void reapExpired() {
        String now = TimeUtil.nowIso();
        List<String> ids = jdbc.queryForList(
                "SELECT reservation_id FROM reservations WHERE status = 'RESERVED' AND expires_at <= ? ORDER BY expires_at ASC LIMIT 200",
                String.class, now);
        int count = 0;
        for (String id : ids) {
            Map<String, Object> r = release(id, "EXPIRED", "ttl-reaper-" + id);
            if (Boolean.TRUE.equals(r.get("ok")) && !Boolean.TRUE.equals(r.get("idempotent"))) count++;
        }
        if (count > 0) {
            metrics.incCounter("reservations_expired_total", Map.of(), count);
            logger.info("reservations_reaped", Map.of("count", count));
        }
    }
}
