package com.blinkut.checkout;

import com.blinkut.common.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class CheckoutSagaTest {
    private CheckoutSagaService saga;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        String dbName = "chktest_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
                "sa", "");
        jdbc = new JdbcTemplate(ds);
        new SchemaInitializer(jdbc).initSchemaAndSeed();

        BlinkutConfig config = new BlinkutConfig();
        OutboxRepository outbox = new OutboxRepository(jdbc);
        EventBroker broker = new EventBroker(jdbc);
        ServiceHttpClient http = new ServiceHttpClient(config, "checkout-test");
        RedMetrics metrics = new RedMetrics("checkout-test", config);
        JsonLogger logger = new JsonLogger("checkout-test", config);
        saga = new CheckoutSagaService(jdbc, outbox, broker, http, config, metrics, logger);
    }

    @Test
    void idempotencyKeyReplaysSameOrderAndRejectsPayloadMismatch() {
        String hashA = CheckoutSagaService.sha256("{\"reservation_id\":\"res_a\"}");
        String hashB = CheckoutSagaService.sha256("{\"reservation_id\":\"res_b\"}");

        Map<String, Object> first = saga.createOrder(
                "idem-key-1", hashA, "ord_1", "res_a", "user_1", "store-1", "iphone-16", 1, 99900, "cid-1");
        assertTrue(Boolean.TRUE.equals(first.get("ok")));
        assertFalse(Boolean.TRUE.equals(first.get("idempotent")));

        Map<String, Object> replay = saga.createOrder(
                "idem-key-1", hashA, "ord_2", "res_a", "user_1", "store-1", "iphone-16", 1, 99900, "cid-2");
        assertTrue(Boolean.TRUE.equals(replay.get("ok")));
        assertTrue(Boolean.TRUE.equals(replay.get("idempotent")));
        @SuppressWarnings("unchecked")
        Map<String, Object> replayBody = (Map<String, Object>) replay.get("body");
        assertEquals("ord_1", replayBody.get("id"));

        Map<String, Object> conflict = saga.createOrder(
                "idem-key-1", hashB, "ord_3", "res_b", "user_1", "store-1", "iphone-16", 1, 99900, "cid-3");
        assertFalse(Boolean.TRUE.equals(conflict.get("ok")));
        assertEquals("IDEMPOTENCY_CONFLICT", conflict.get("reason"));
    }

    @Test
    void webhookDeduplicationAndTerminalStateGuard() {
        String hash = CheckoutSagaService.sha256("{\"reservation_id\":\"res_w\"}");
        saga.createOrder("idem-w", hash, "ord_w", "res_w", "user_w", "store-1", "iphone-16", 1, 99900, "cid-w");

        Map<String, Object> ok1 = saga.recordWebhook("evt_1", "ord_w", "CONFIRMED", "pay_1", null, "cid-w");
        assertTrue(Boolean.TRUE.equals(ok1.get("ok")));
        assertFalse(Boolean.TRUE.equals(ok1.get("duplicate")));

        // Duplicate event_id must be ignored
        Map<String, Object> dup = saga.recordWebhook("evt_1", "ord_w", "CONFIRMED", "pay_1", null, "cid-w");
        assertTrue(Boolean.TRUE.equals(dup.get("ok")));
        assertTrue(Boolean.TRUE.equals(dup.get("duplicate")));

        // Out-of-order FAILED webhook after CONFIRMED must NOT regress order status
        Map<String, Object> lateFail = saga.recordWebhook("evt_2", "ord_w", "FAILED", "pay_1", "LATE_FAIL", "cid-w");
        assertTrue(Boolean.TRUE.equals(lateFail.get("ok")));
        assertTrue(Boolean.TRUE.equals(lateFail.get("duplicate")));
        assertEquals("CONFIRMED", saga.getOrder("ord_w").get("status"));

        // Exactly 2 outbox events: order.created + order.confirmed (no duplicate or order.failed)
        Integer outboxCount = jdbc.queryForObject(
                "SELECT COUNT(*) FROM outbox WHERE event_type IN ('order.created','order.confirmed','order.failed')",
                Integer.class);
        assertEquals(2, outboxCount);
    }
}
