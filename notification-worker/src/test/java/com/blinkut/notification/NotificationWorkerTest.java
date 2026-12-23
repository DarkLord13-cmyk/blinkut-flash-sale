package com.blinkut.notification;

import com.blinkut.common.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NotificationWorkerTest {
    private NotificationWorkerController worker;
    private EventBroker broker;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() {
        String dbName = "notiftest_" + UUID.randomUUID().toString().replace("-", "");
        DriverManagerDataSource ds = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=15000",
                "sa", "");
        jdbc = new JdbcTemplate(ds);
        new SchemaInitializer(jdbc).initSchemaAndSeed();

        BlinkutConfig config = new BlinkutConfig();
        broker = new EventBroker(jdbc);
        RedMetrics metrics = new RedMetrics("notif-test", config);
        JsonLogger logger = new JsonLogger("notif-test", config);
        worker = new NotificationWorkerController(jdbc, broker, config, metrics, logger);
    }

    @Test
    @SuppressWarnings("unchecked")
    void poisonMessageRetriesMovesToDlqAndReplaysCleanly() {
        EventEnvelope poison = EventEnvelope.of(
                EventTypes.ORDER_CONFIRMED, "store-1", "iphone-16", 0L, "cid-p1", "dlq-test",
                Map.of("order_id", "ord_p1", "user_id", "u1", "store_id", "store-1", "product_id", "iphone-16", "qty", 1, "_poison", true)
        );
        broker.publish(EventTypes.STREAM_EVENTS, poison);

        worker.pollEvents();

        // Must have been moved to DLQ after inline retries and ACKed past the head of the stream
        Map<String, Object> dlq = worker.listDlq("DEAD");
        assertEquals(1, ((Number) dlq.get("count")).intValue());
        List<Map<String, Object>> msgs = (List<Map<String, Object>>) dlq.get("messages");
        long dlqId = ((Number) msgs.get(0).get("id")).longValue();
        assertEquals(poison.eventId(), msgs.get(0).get("event_id"));
        assertEquals(3, ((Number) msgs.get(0).get("retries")).intValue());

        Map<String, Object> streamStats = broker.stats(EventTypes.STREAM_EVENTS);
        List<Map<String, Object>> groups = (List<Map<String, Object>>) streamStats.get("groups");
        Map<String, Object> notifGroup = groups.stream()
                .filter(g -> "notification-cg".equals(g.get("consumer_group")))
                .findFirst().orElseThrow();
        assertEquals(0L, ((Number) notifGroup.get("lag")).longValue());

        // Replay must process the message, record notification, and mark DLQ entry REPLAYED
        Map<String, Object> replay = worker.replayDlq(Map.of("id", dlqId));
        assertEquals(1, ((Number) replay.get("replayed_count")).intValue());
        assertEquals(0, ((Number) worker.listDlq("DEAD").get("count")).intValue());
        assertEquals(1, ((Number) worker.listDlq("REPLAYED").get("count")).intValue());
        assertEquals(1, ((Number) worker.listNotifications(10).get("count")).intValue());
    }

    @Test
    void duplicateOrderConfirmedEventCreatesOnlyOneNotification() {
        EventEnvelope confirmed = EventEnvelope.of(
                EventTypes.ORDER_CONFIRMED, "store-1", "ps5-slim", 0L, "cid-d1", "checkout-service",
                Map.of("order_id", "ord_dup", "user_id", "u2", "store_id", "store-1", "product_id", "ps5-slim", "qty", 1)
        );
        assertTrue(worker.process(confirmed));
        assertFalse(worker.process(confirmed));
        assertEquals(1, ((Number) worker.listNotifications(10).get("count")).intValue());
    }
}
