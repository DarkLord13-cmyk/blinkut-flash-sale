package com.blinkut.inventory;

import com.blinkut.common.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class InventoryConcurrencyTest {
    private InventoryCoreService core;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        String dbName = "invtest_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
                "sa", "");
        jdbc = new JdbcTemplate(ds);
        BlinkutConfig config = new BlinkutConfig();
        SchemaInitializer schema = new SchemaInitializer(jdbc);
        OutboxRepository outbox = new OutboxRepository(jdbc);
        EventBroker broker = new EventBroker(jdbc);
        RedMetrics metrics = new RedMetrics("inventory-test", config);
        JsonLogger logger = new JsonLogger("inventory-test", config);
        core = new InventoryCoreService(jdbc, outbox, broker, schema, metrics, logger);
        core.init();
    }

    @Test
    void zeroOversellUnder100ConcurrentThreads() throws Exception {
        core.seedProduct("store-race", "hot-sku", 20, "Hot Flash SKU", 99900, "seed-corr");

        int threads = 100;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger reserved = new AtomicInteger();
        AtomicInteger soldOut = new AtomicInteger();

        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        go.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    Map<String, Object> res = core.reserve("store-race", "hot-sku", "user_" + idx, 1, 60, "corr-" + idx);
                    if (Boolean.TRUE.equals(res.get("ok"))) {
                        reserved.incrementAndGet();
                    } else if ("SOLD_OUT".equals(res.get("reason"))) {
                        soldOut.incrementAndGet();
                    }
                }));
            }
            assertTrue(ready.await(10, TimeUnit.SECONDS));
            go.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(20, reserved.get(), "Exactly 20 reservations must succeed");
        assertEquals(80, soldOut.get(), "Exactly 80 reservations must fail as SOLD_OUT");

        Map<String, Object> inv = core.getInventoryItem("store-race", "hot-sku");
        assertEquals(0, ((Number) inv.get("available")).intValue());
        assertEquals(20, ((Number) inv.get("reserved")).intValue());
        assertEquals(0, ((Number) inv.get("sold")).intValue());
        assertEquals(0, ((Number) core.audit().get("oversell_count")).intValue());
    }

    @Test
    void expiredReservationIsReleasedAndConfirmAfterExpiryFails() throws Exception {
        core.seedProduct("store-ttl", "ttl-sku", 1, "TTL SKU", 50000, "ttl-seed");
        Map<String, Object> res = core.reserve("store-ttl", "ttl-sku", "user_1", 1, 0, "ttl-res");
        assertTrue(Boolean.TRUE.equals(res.get("ok")));
        String resId = String.valueOf(res.get("reservation_id"));

        // Ensure expires_at is in the past and run reaper
        Thread.sleep(20);
        core.reapExpired();

        Map<String, Object> inv = core.getInventoryItem("store-ttl", "ttl-sku");
        assertEquals(1, ((Number) inv.get("available")).intValue());
        assertEquals(0, ((Number) inv.get("reserved")).intValue());

        // Late confirm after expiry must be rejected (prevents webhook vs TTL double-allocation race)
        Map<String, Object> lateConfirm = core.confirm(resId, "late-webhook");
        assertFalse(Boolean.TRUE.equals(lateConfirm.get("ok")));
        assertEquals("INVALID_STATE_EXPIRED", lateConfirm.get("reason"));
    }
}
