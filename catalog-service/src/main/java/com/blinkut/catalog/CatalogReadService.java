package com.blinkut.catalog;

import com.blinkut.common.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

@Service
public class CatalogReadService {
    public static final String CONSUMER_GROUP = "catalog-cg";
    private final JdbcTemplate jdbc;
    private final EventBroker broker;
    private final BlinkutConfig config;
    private final RedMetrics metrics;
    private final JsonLogger logger;

    private final ConcurrentHashMap<String, CacheEntry> storeCache = new ConcurrentHashMap<>();
    private final AtomicBoolean consumerRunning = new AtomicBoolean(true);
    private final AtomicLong eventsApplied = new AtomicLong(0);
    private final AtomicLong eventsDuplicate = new AtomicLong(0);
    private volatile String lastConsumedAt;

    public CatalogReadService(JdbcTemplate jdbc, EventBroker broker, BlinkutConfig config,
                              RedMetrics metrics, JsonLogger logger) {
        this.jdbc = jdbc;
        this.broker = broker;
        this.config = config;
        this.metrics = metrics;
        this.logger = logger;
    }

    @Scheduled(fixedDelay = 80)
    public synchronized void pollEvents() {
        if (!consumerRunning.get()) return;
        try {
            List<EventBroker.StreamMessage> msgs = broker.readGroup(EventTypes.STREAM_EVENTS, CONSUMER_GROUP, 100);
            for (EventBroker.StreamMessage m : msgs) {
                EventEnvelope env = m.envelope();
                boolean applied = applyEvent(env);
                if (applied) {
                    eventsApplied.incrementAndGet();
                    metrics.incCounter("catalog_events_applied_total", Map.of("event_type", env.eventType()), 1);
                    if (env.storeId() != null) {
                        storeCache.remove(env.storeId());
                        metrics.incCounter("catalog_cache_invalidations_total", Map.of("store_id", env.storeId()), 1);
                    }
                } else {
                    eventsDuplicate.incrementAndGet();
                }
                broker.ack(EventTypes.STREAM_EVENTS, CONSUMER_GROUP, m.id());
                lastConsumedAt = Instant.now().toString();
            }
        } catch (Exception e) {
            logger.error("catalog_poll_error", Map.of("error", e.getMessage()));
        }
    }

    @Transactional
    public boolean applyEvent(EventEnvelope env) {
        Integer seen = jdbc.queryForObject(
                "SELECT COUNT(*) FROM processed_events WHERE consumer_group = ? AND event_id = ?",
                Integer.class, CONSUMER_GROUP, env.eventId());
        if (seen != null && seen > 0) return false;

        Map<String, Object> p = env.payload() == null ? Map.of() : env.payload();
        String now = Instant.now().toString();

        if (env.eventType().startsWith("inventory.")) {
            String storeId = String.valueOf(p.get("store_id"));
            String productId = String.valueOf(p.get("product_id"));
            long incomingSeq = p.get("product_seq") instanceof Number n ? n.longValue() : env.productSeq();
            List<Map<String, Object>> cur = jdbc.queryForList(
                    "SELECT last_seq FROM catalog_read_model WHERE store_id = ? AND product_id = ?", storeId, productId);
            boolean shouldUpdate = cur.isEmpty()
                    || incomingSeq >= ((Number) cur.get(0).get("last_seq")).longValue()
                    || EventTypes.INVENTORY_SEEDED.equals(env.eventType());
            if (shouldUpdate) {
                String name = String.valueOf(p.getOrDefault("name", "Product " + productId));
                int price = p.get("price_paise") instanceof Number n ? n.intValue() : 99900;
                int total = p.get("total_stock") instanceof Number n ? n.intValue() : 0;
                int avail = p.get("available") instanceof Number n ? n.intValue() : 0;
                int res = p.get("reserved") instanceof Number n ? n.intValue() : 0;
                int sold = p.get("sold") instanceof Number n ? n.intValue() : 0;
                if (cur.isEmpty()) {
                    jdbc.update("""
                            INSERT INTO catalog_read_model (store_id, product_id, name, price_paise, total_stock, available, reserved, sold, last_seq, updated_at)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """, storeId, productId, name, price, total, avail, res, sold, incomingSeq, now);
                } else {
                    jdbc.update("""
                            UPDATE catalog_read_model SET name=?, price_paise=?, total_stock=?, available=?, reserved=?, sold=?, last_seq=?, updated_at=?
                            WHERE store_id=? AND product_id=?
                            """, name, price, total, avail, res, sold, incomingSeq, now, storeId, productId);
                }
            }
        }

        if (EventTypes.ORDER_CONFIRMED.equals(env.eventType())) {
            jdbc.update("""
                    INSERT INTO sales_events (event_id, store_id, product_id, qty, sold_at)
                    VALUES (?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """, env.eventId(), p.get("store_id"), p.get("product_id"),
                    p.get("qty") instanceof Number n ? n.intValue() : 1,
                    String.valueOf(p.getOrDefault("sold_at", now)));
        }

        jdbc.update("INSERT INTO processed_events (consumer_group, event_id, processed_at) VALUES (?, ?, ?)",
                CONSUMER_GROUP, env.eventId(), now);
        return true;
    }

    public CacheResult getStoreProducts(String storeId) {
        long now = System.currentTimeMillis();
        CacheEntry hit = storeCache.get(storeId);
        if (hit != null && hit.expiresAt() > now) {
            metrics.incCounter("catalog_cache_hits_total", Map.of(), 1);
            return new CacheResult(true, hit.data());
        }
        metrics.incCounter("catalog_cache_misses_total", Map.of(), 1);
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM catalog_read_model WHERE store_id = ? ORDER BY product_id ASC", storeId);
        List<Map<String, Object>> products = rows.stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>(r);
            int pricePaise = ((Number) r.get("price_paise")).intValue();
            int avail = ((Number) r.get("available")).intValue();
            m.put("price_inr", Math.round(pricePaise) / 100.0);
            m.put("in_stock", avail > 0);
            return m;
        }).toList();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("store_id", storeId);
        payload.put("products", products);
        payload.put("source", "cqrs-read-model");
        payload.put("cached_at", Instant.ofEpochMilli(now).toString());
        storeCache.put(storeId, new CacheEntry(payload, now + config.catalogCacheTtlMs));
        return new CacheResult(false, payload);
    }

    public Map<String, Object> findNearestStores(String productId, double lat, double lng, int qty, String excludeStoreId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT s.store_id, s.name, s.city, s.lat, s.lng, c.available, c.price_paise
                FROM stores s JOIN catalog_read_model c ON c.store_id = s.store_id
                WHERE c.product_id = ? AND c.available >= ?
                """, productId, qty);
        List<Map<String, Object>> candidates = rows.stream()
                .filter(r -> excludeStoreId == null || !excludeStoreId.equals(r.get("store_id")))
                .map(r -> {
                    Map<String, Object> m = new LinkedHashMap<>(r);
                    double d = haversineKm(lat, lng, ((Number) r.get("lat")).doubleValue(), ((Number) r.get("lng")).doubleValue());
                    m.put("distance_km", Math.round(d * 100.0) / 100.0);
                    return m;
                })
                .sorted(Comparator.comparingDouble(m -> ((Number) m.get("distance_km")).doubleValue()))
                .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("product_id", productId);
        out.put("qty", qty);
        out.put("nearest", candidates.isEmpty() ? null : candidates.get(0));
        out.put("candidates", candidates);
        return out;
    }

    public Map<String, Object> getRestockSuggestions(int windowMinutes, int targetCoverMinutes) {
        String since = Instant.now().minusSeconds(windowMinutes * 60L).toString();
        Map<String, Integer> salesMap = new HashMap<>();
        jdbc.query("SELECT store_id, product_id, SUM(qty) AS sold_qty FROM sales_events WHERE sold_at >= ? GROUP BY store_id, product_id",
                rs -> {
                    salesMap.put(rs.getString("store_id") + "::" + rs.getString("product_id"), rs.getInt("sold_qty"));
                }, since);
        List<Map<String, Object>> items = jdbc.queryForList("SELECT * FROM catalog_read_model ORDER BY store_id, product_id");
        List<Map<String, Object>> suggestions = items.stream().map(item -> {
            String key = item.get("store_id") + "::" + item.get("product_id");
            int avail = ((Number) item.get("available")).intValue();
            int soldTotal = ((Number) item.get("sold")).intValue();
            int soldWin = salesMap.getOrDefault(key, 0);
            double vel = soldWin > 0 ? (double) soldWin / Math.max(1, windowMinutes)
                    : (soldTotal > 0 ? (double) soldTotal / Math.max(1, windowMinutes) : 0.0);
            Double eta = vel > 0 ? Math.round((avail / vel) * 10.0) / 10.0 : null;
            int needed = (avail <= 10 && vel == 0) ? Math.max(0, 50 - avail) : Math.max(0, (int) Math.ceil(vel * targetCoverMinutes) - avail);
            String urgency = avail == 0 ? "CRITICAL" : (eta != null && eta <= 15) ? "HIGH" : (eta != null && eta <= 45) ? "MEDIUM" : "LOW";
            Map<String, Object> s = new LinkedHashMap<>();
            s.put("store_id", item.get("store_id"));
            s.put("product_id", item.get("product_id"));
            s.put("name", item.get("name"));
            s.put("available", avail);
            s.put("sold_total", soldTotal);
            s.put("sold_window", soldWin);
            s.put("velocity_per_min", Math.round(vel * 1000.0) / 1000.0);
            s.put("stockout_eta_minutes", eta);
            s.put("suggested_restock_qty", needed);
            s.put("urgency", urgency);
            return s;
        }).toList();
        return Map.of("window_minutes", windowMinutes, "target_cover_minutes", targetCoverMinutes,
                "generated_at", Instant.now().toString(), "suggestions", suggestions);
    }

    @Transactional
    public synchronized Map<String, Object> replayAll(String cid) {
        consumerRunning.set(false);
        try {
            jdbc.update("DELETE FROM catalog_read_model");
            jdbc.update("DELETE FROM sales_events");
            jdbc.update("DELETE FROM processed_events WHERE consumer_group = ?", CONSUMER_GROUP);
            storeCache.clear();
            List<EventBroker.StreamMessage> all = broker.readAll(EventTypes.STREAM_EVENTS, 50000);
            int applied = 0;
            for (EventBroker.StreamMessage m : all) {
                if (applyEvent(m.envelope())) applied++;
            }
            broker.resetGroupOffset(EventTypes.STREAM_EVENTS, CONSUMER_GROUP, 0);
            if (!all.isEmpty()) {
                broker.ack(EventTypes.STREAM_EVENTS, CONSUMER_GROUP, all.get(all.size() - 1).id());
            }
            metrics.incCounter("catalog_replays_total", Map.of(), 1);
            logger.info("catalog_replay_completed", Map.of("correlation_id", cid, "stream_events", all.size(), "replayed", applied));
            return Map.of("ok", true, "stream_events", all.size(), "replayed", applied);
        } finally {
            consumerRunning.set(true);
        }
    }

    public Map<String, Object> health() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "ok");
        out.put("service", "catalog-service");
        out.put("consumer_group", CONSUMER_GROUP);
        out.put("events_applied", eventsApplied.get());
        out.put("events_duplicate", eventsDuplicate.get());
        out.put("cache_entries", storeCache.size());
        out.put("last_consumed_at", lastConsumedAt);
        return out;
    }

    private static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    public record CacheEntry(Map<String, Object> data, long expiresAt) {}
    public record CacheResult(boolean hit, Map<String, Object> data) {}
}
