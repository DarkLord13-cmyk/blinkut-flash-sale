package com.blinkut.catalog;

import com.blinkut.common.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CatalogReadServiceTest {
    private CatalogReadService catalog;
    private EventBroker broker;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        String dbName = "cattest_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
                "sa", "");
        jdbc = new JdbcTemplate(ds);
        new SchemaInitializer(jdbc).initSchemaAndSeed();

        BlinkutConfig config = new BlinkutConfig();
        broker = new EventBroker(jdbc);
        RedMetrics metrics = new RedMetrics("catalog-test", config);
        JsonLogger logger = new JsonLogger("catalog-test", config);
        catalog = new CatalogReadService(jdbc, broker, config, metrics, logger);
    }

    @Test
    void enforcesIdempotencyAndMonotonicProductSeqOrdering() {
        EventEnvelope seq5 = EventEnvelope.of(
                EventTypes.INVENTORY_RESERVED, "store-1", "iphone-16", 5L, "cid-1", "inventory-service",
                Map.of("store_id", "store-1", "product_id", "iphone-16", "name", "iPhone 16 Pro Flash Drop",
                        "price_paise", 11990000, "total_stock", 100, "available", 95, "reserved", 5, "sold", 0, "product_seq", 5L)
        );
        assertTrue(catalog.applyEvent(seq5));
        // Duplicate event_id must be skipped
        assertFalse(catalog.applyEvent(seq5));

        // Stale out-of-order event (seq 3 < seq 5) must NOT overwrite newer read model state
        EventEnvelope staleSeq3 = EventEnvelope.of(
                EventTypes.INVENTORY_RESERVED, "store-1", "iphone-16", 3L, "cid-2", "inventory-service",
                Map.of("store_id", "store-1", "product_id", "iphone-16", "name", "iPhone 16 Pro Flash Drop",
                        "price_paise", 11990000, "total_stock", 100, "available", 99, "reserved", 1, "sold", 0, "product_seq", 3L)
        );
        assertTrue(catalog.applyEvent(staleSeq3));

        CatalogReadService.CacheResult res = catalog.getStoreProducts("store-1");
        assertFalse(res.hit());
        assertTrue(catalog.getStoreProducts("store-1").hit());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> products = (List<Map<String, Object>>) res.data().get("products");
        Map<String, Object> iphone = products.stream()
                .filter(p -> "iphone-16".equals(p.get("product_id"))).findFirst().orElseThrow();
        assertEquals(95, ((Number) iphone.get("available")).intValue());
        assertEquals(5L, ((Number) iphone.get("last_seq")).longValue());
    }

    @Test
    void pollInvalidatesCacheAndReplayRebuildsFromOffsetZero() {
        // Warm cache
        CatalogReadService.CacheResult miss = catalog.getStoreProducts("store-1");
        assertFalse(miss.hit());
        assertTrue(catalog.getStoreProducts("store-1").hit());

        // Publish seeded + confirmed events to stream
        broker.publish(EventTypes.STREAM_EVENTS, EventEnvelope.of(
                EventTypes.INVENTORY_SEEDED, "store-1", "replay-sku", 1L, "cid-r1", "inventory-service",
                Map.of("store_id", "store-1", "product_id", "replay-sku", "name", "Replay SKU",
                        "price_paise", 49900, "total_stock", 10, "available", 10, "reserved", 0, "sold", 0, "product_seq", 1L)
        ));
        broker.publish(EventTypes.STREAM_EVENTS, EventEnvelope.of(
                EventTypes.INVENTORY_CONFIRMED, "store-1", "replay-sku", 2L, "cid-r2", "inventory-service",
                Map.of("store_id", "store-1", "product_id", "replay-sku", "name", "Replay SKU",
                        "price_paise", 49900, "total_stock", 10, "available", 7, "reserved", 0, "sold", 3, "product_seq", 2L)
        ));
        broker.publish(EventTypes.STREAM_EVENTS, EventEnvelope.of(
                EventTypes.ORDER_CONFIRMED, "store-1", "replay-sku", 0L, "cid-r3", "checkout-service",
                Map.of("store_id", "store-1", "product_id", "replay-sku", "qty", 3, "sold_at", Instant.now().toString())
        ));

        catalog.pollEvents();

        // Cache must have been invalidated by incoming store-1 events
        CatalogReadService.CacheResult afterPoll = catalog.getStoreProducts("store-1");
        assertFalse(afterPoll.hit());

        // Wipe and rebuild completely from stream events
        Map<String, Object> replay = catalog.replayAll("cid-replay");
        assertEquals(true, replay.get("ok"));
        assertEquals(3, ((Number) replay.get("replayed")).intValue());

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> products = (List<Map<String, Object>>) catalog.getStoreProducts("store-1").data().get("products");
        Map<String, Object> sku = products.stream()
                .filter(p -> "replay-sku".equals(p.get("product_id"))).findFirst().orElseThrow();
        assertEquals(7, ((Number) sku.get("available")).intValue());
        assertEquals(3, ((Number) sku.get("sold")).intValue());

        // Restock velocity should reflect the 3 sold units
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> suggestions = (List<Map<String, Object>>) catalog.getRestockSuggestions(15, 60).get("suggestions");
        Map<String, Object> rs = suggestions.stream()
                .filter(s -> "store-1".equals(s.get("store_id")) && "replay-sku".equals(s.get("product_id")))
                .findFirst().orElseThrow();
        assertEquals(3, ((Number) rs.get("sold_window")).intValue());
        assertTrue(((Number) rs.get("velocity_per_min")).doubleValue() > 0);
    }

    @Test
    void ranksNearestStoresWithStockUsingHaversineDistance() {
        // Zero out store-1 and verify store-2 (Koramangala) ranks ahead of store-5 (Mumbai)
        catalog.applyEvent(EventEnvelope.of(
                EventTypes.INVENTORY_SEEDED, "store-1", "ps5-slim", 2L, "cid-n1", "inventory-service",
                Map.of("store_id", "store-1", "product_id", "ps5-slim", "name", "PS5 Slim",
                        "price_paise", 4499000, "total_stock", 0, "available", 0, "reserved", 0, "sold", 0, "product_seq", 2L)
        ));

        Map<String, Object> res = catalog.findNearestStores("ps5-slim", 12.9784, 77.6408, 1, "store-1");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> candidates = (List<Map<String, Object>>) res.get("candidates");
        assertFalse(candidates.isEmpty());
        assertEquals("store-2", candidates.get(0).get("store_id"));
        double firstDist = ((Number) candidates.get(0).get("distance_km")).doubleValue();
        double lastDist = ((Number) candidates.get(candidates.size() - 1).get("distance_km")).doubleValue();
        assertTrue(firstDist < lastDist);
    }
}
