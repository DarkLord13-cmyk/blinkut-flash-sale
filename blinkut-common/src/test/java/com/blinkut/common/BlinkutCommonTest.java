package com.blinkut.common;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class BlinkutCommonTest {
    @Test
    void jwtSignAndVerifyRoundTrip() {
        String token = AuthUtil.signJwt("eval_user_1", "test-secret", 3600);
        AuthUtil.VerifyResult vr = AuthUtil.verifyJwt(token, "test-secret");
        assertTrue(vr.valid());
        assertEquals("eval_user_1", vr.subject());
        assertFalse(AuthUtil.verifyJwt(token, "wrong-secret").valid());
    }

    @Test
    void serviceTokenRoundTrip() {
        String tok = AuthUtil.signServiceToken("api-gateway", "svc-secret");
        AuthUtil.VerifyResult vr = AuthUtil.verifyServiceToken(tok, "svc-secret", 60);
        assertTrue(vr.valid());
        assertEquals("api-gateway", vr.subject());
        assertFalse(AuthUtil.verifyServiceToken(tok, "bad-secret", 60).valid());
    }

    @Test
    void webhookExactHmacSpecVerification() {
        String raw = "{\"order_id\":\"ord_123\",\"event_type\":\"payment.succeeded\"}";
        long now = Instant.now().getEpochSecond();
        String sig = WebhookSigner.sign(raw, "whsec_aiopen_r2_test", now);
        assertTrue(sig.startsWith("t=" + now + ",v1="));
        assertTrue(WebhookSigner.verify(sig, raw, "whsec_aiopen_r2_test", 300).valid());
        assertFalse(WebhookSigner.verify(sig, raw + " ", "whsec_aiopen_r2_test", 300).valid());
        assertFalse(WebhookSigner.verify(sig, raw, "wrong_secret", 300).valid());
    }

    @Test
    void timeUtilFormatsFixedWidthUtcAndPreservesLexOrdering() {
        String wholeSec = TimeUtil.formatIso(Instant.parse("2026-12-26T10:00:00Z"));
        String plus50ms = TimeUtil.formatIso(Instant.parse("2026-12-26T10:00:00.050Z"));
        assertEquals("2026-12-26T10:00:00.000Z", wholeSec);
        assertEquals("2026-12-26T10:00:00.050Z", plus50ms);
        assertTrue(wholeSec.compareTo(plus50ms) < 0);
    }

    @Test
    void dataSourcePoolSizingRespectsDefaultsAndExplicitOverride() {
        assertEquals(12, DataSourceConfig.resolvePoolSize(0, "inventory-service"));
        assertEquals(8, DataSourceConfig.resolvePoolSize(0, "checkout-service"));
        assertEquals(6, DataSourceConfig.resolvePoolSize(0, "catalog-service"));
        assertEquals(4, DataSourceConfig.resolvePoolSize(0, "notification-worker"));
        assertEquals(16, DataSourceConfig.resolvePoolSize(16, "notification-worker"));
    }

    @Test
    void outboxPrefixFilteringIsolatesInventoryAndOrderEvents() {
        String dbName = "outboxtest_" + UUID.randomUUID().toString().replace("-", "");
        JdbcTemplate jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
                "sa", ""));
        new SchemaInitializer(jdbc).initSchemaAndSeed();
        OutboxRepository outbox = new OutboxRepository(jdbc);

        outbox.insert(EventEnvelope.of(EventTypes.INVENTORY_RESERVED, "s1", "p1", 1, "c1", "inventory-service", Map.of()));
        outbox.insert(EventEnvelope.of(EventTypes.ORDER_CREATED, "s1", "p1", 0, "c2", "checkout-service", Map.of()));

        List<OutboxRepository.OutboxRow> invRows = outbox.fetchUnpublishedByPrefix("inventory.", 10, false);
        List<OutboxRepository.OutboxRow> ordRows = outbox.fetchUnpublishedByPrefix("order.", 10, false);
        assertEquals(1, invRows.size());
        assertEquals(EventTypes.INVENTORY_RESERVED, invRows.get(0).eventType());
        assertEquals(1, ordRows.size());
        assertEquals(EventTypes.ORDER_CREATED, ordRows.get(0).eventType());
    }
}
