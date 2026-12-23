package com.blinkut.notification;

import com.blinkut.common.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

@RestController
public class NotificationWorkerController {
    private static final String CONSUMER_GROUP = "notification-cg";
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final JdbcTemplate jdbc;
    private final EventBroker broker;
    private final BlinkutConfig config;
    private final RedMetrics metrics;
    private final JsonLogger logger;

    private final ConcurrentHashMap<String, Integer> retryCounts = new ConcurrentHashMap<>();
    private final Set<String> allowPoisonReplay = ConcurrentHashMap.newKeySet();
    private final AtomicLong processedSession = new AtomicLong(0);
    private final AtomicLong dupSkipped = new AtomicLong(0);

    public NotificationWorkerController(JdbcTemplate jdbc, EventBroker broker, BlinkutConfig config,
                                        RedMetrics metrics, JsonLogger logger) {
        this.jdbc = jdbc;
        this.broker = broker;
        this.config = config;
        this.metrics = metrics;
        this.logger = logger;
    }

    @Scheduled(fixedDelay = 100)
    public synchronized void pollEvents() {
        try {
            List<EventBroker.StreamMessage> msgs = broker.readGroup(EventTypes.STREAM_EVENTS, CONSUMER_GROUP, 50);
            for (EventBroker.StreamMessage m : msgs) {
                EventEnvelope env = m.envelope();
                int maxRetries = Math.max(1, config.consumerMaxRetries);
                Exception lastErr = null;
                boolean succeeded = false;

                for (int attempt = 1; attempt <= maxRetries; attempt++) {
                    try {
                        boolean inserted = process(env);
                        if (inserted) {
                            processedSession.incrementAndGet();
                            metrics.incCounter("notifications_sent_total", Map.of("event_type", env.eventType()), 1);
                        }
                        retryCounts.remove(env.eventId());
                        broker.ack(EventTypes.STREAM_EVENTS, CONSUMER_GROUP, m.id());
                        succeeded = true;
                        break;
                    } catch (Exception e) {
                        lastErr = e;
                        retryCounts.put(env.eventId(), attempt);
                        metrics.incCounter("notification_processing_errors_total", Map.of("event_type", env.eventType()), 1);
                        if (attempt < maxRetries) {
                            Thread.sleep(40L * attempt);
                        }
                    }
                }

                if (!succeeded) {
                    pushDlq(env, lastErr == null ? "Unknown error" : lastErr.getMessage(), maxRetries);
                    retryCounts.remove(env.eventId());
                    metrics.incCounter("dlq_messages_total", Map.of("consumer_group", CONSUMER_GROUP), 1);
                    logger.error("notification_moved_to_dlq", Map.of(
                            "event_id", env.eventId(),
                            "retries", maxRetries,
                            "error", lastErr == null ? "Unknown error" : lastErr.getMessage()
                    ));
                    // ACK past the poison message so Redis PEL / head-of-line cannot stall the group.
                    broker.ack(EventTypes.STREAM_EVENTS, CONSUMER_GROUP, m.id());
                }
            }
        } catch (Exception e) {
            logger.error("notification_poll_error", Map.of("error", e.getMessage()));
        }
    }

    @Transactional
    protected boolean process(EventEnvelope env) {
        Map<String, Object> p = env.payload() == null ? Map.of() : env.payload();
        if (Boolean.TRUE.equals(p.get("_poison")) && !allowPoisonReplay.contains(env.eventId())) {
            throw new IllegalStateException("Simulated downstream push-provider outage (poison event)");
        }
        String text = switch (env.eventType()) {
            case EventTypes.ORDER_CONFIRMED -> "Order " + p.get("order_id") + " CONFIRMED! " + p.get("qty") + "x " + p.get("product_id") + " from " + p.get("store_id") + " will arrive in 10 mins.";
            case EventTypes.ORDER_FAILED -> "Order " + p.get("order_id") + " failed (" + p.getOrDefault("failure_reason", "payment failed") + "). Stock released.";
            case EventTypes.ORDER_CREATED -> "Order " + p.get("order_id") + " received — awaiting payment confirmation.";
            case EventTypes.INVENTORY_RELEASED -> "EXPIRED".equals(p.get("reason"))
                    ? "Reservation " + p.get("reservation_id") + " expired and stock returned." : null;
            default -> null;
        };
        if (text == null) return false;

        Integer seen = jdbc.queryForObject(
                "SELECT COUNT(*) FROM processed_events WHERE consumer_group = ? AND event_id = ?",
                Integer.class, CONSUMER_GROUP, env.eventId());
        if (seen != null && seen > 0) {
            dupSkipped.incrementAndGet();
            return false;
        }
        String now = Instant.now().toString();
        jdbc.update("""
                INSERT INTO notifications (event_id, order_id, user_id, channel, message, status, created_at)
                VALUES (?, ?, ?, 'push', ?, 'SENT', ?) ON CONFLICT DO NOTHING
                """, env.eventId(), p.get("order_id"), String.valueOf(p.getOrDefault("user_id", "customer")), text, now);
        jdbc.update("INSERT INTO processed_events (consumer_group, event_id, processed_at) VALUES (?, ?, ?)",
                CONSUMER_GROUP, env.eventId(), now);
        return true;
    }

    private void pushDlq(EventEnvelope env, String error, int retries) {
        try {
            jdbc.update("""
                    INSERT INTO dlq_messages (consumer_group, stream_name, event_id, event_type, envelope, error_message, retries, status, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, 'DEAD', ?)
                    """, CONSUMER_GROUP, EventTypes.STREAM_EVENTS, env.eventId(), env.eventType(),
                    MAPPER.writeValueAsString(env), error, retries, Instant.now().toString());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @GetMapping("/health")
    public Map<String, Object> health() {
        long pid = ProcessHandle.current().pid();
        Integer total = jdbc.queryForObject("SELECT COUNT(*) FROM notifications", Integer.class);
        Integer dlqDead = jdbc.queryForObject("SELECT COUNT(*) FROM dlq_messages WHERE status = 'DEAD'", Integer.class);
        Integer dlqReplayed = jdbc.queryForObject("SELECT COUNT(*) FROM dlq_messages WHERE status = 'REPLAYED'", Integer.class);
        return Map.of(
                "status", "ok",
                "service", "notification-worker",
                "consumer_group", CONSUMER_GROUP,
                "pid", pid,
                "processed_session", processedSession.get(),
                "duplicates_skipped", dupSkipped.get(),
                "db_stats", Map.of("total", total == null ? 0 : total, "dlq_dead", dlqDead == null ? 0 : dlqDead,
                        "dlq_replayed", dlqReplayed == null ? 0 : dlqReplayed)
        );
    }

    @GetMapping("/internal/notifications")
    public Map<String, Object> listNotifications(@RequestParam(defaultValue = "50") int limit) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT * FROM notifications ORDER BY id DESC LIMIT ?", Math.min(200, Math.max(1, limit)));
        return Map.of("notifications", rows, "count", rows.size());
    }

    @GetMapping("/internal/dlq")
    public Map<String, Object> listDlq(@RequestParam(required = false) String status) {
        List<Map<String, Object>> rows = (status == null || status.isBlank())
                ? jdbc.queryForList("SELECT * FROM dlq_messages ORDER BY id DESC LIMIT 100")
                : jdbc.queryForList("SELECT * FROM dlq_messages WHERE status = ? ORDER BY id DESC LIMIT 100", status);
        List<Map<String, Object>> out = rows.stream().map(r -> {
            Map<String, Object> m = new LinkedHashMap<>(r);
            try { m.put("envelope", MAPPER.readValue(String.valueOf(r.get("envelope")), Map.class)); } catch (Exception ignored) {}
            return m;
        }).toList();
        return Map.of("messages", out, "count", out.size());
    }

    @PostMapping("/internal/dlq/replay")
    public Map<String, Object> replayDlq(@RequestBody(required = false) Map<String, Object> body) {
        Long targetId = (body != null && body.get("id") instanceof Number n) ? n.longValue() : null;
        List<Map<String, Object>> dead = jdbc.queryForList("SELECT * FROM dlq_messages WHERE status = 'DEAD' ORDER BY id ASC LIMIT 200");
        List<Map<String, Object>> results = new ArrayList<>();
        int replayed = 0;
        for (Map<String, Object> row : dead) {
            long id = ((Number) row.get("id")).longValue();
            if (targetId != null && id != targetId) continue;
            try {
                EventEnvelope env = MAPPER.readValue(String.valueOf(row.get("envelope")), EventEnvelope.class);
                allowPoisonReplay.add(env.eventId());
                try {
                    process(env);
                    jdbc.update("UPDATE dlq_messages SET status = 'REPLAYED', replayed_at = ? WHERE id = ?", Instant.now().toString(), id);
                    replayed++;
                    results.add(Map.of("id", id, "event_id", env.eventId(), "status", "REPLAYED"));
                } finally {
                    allowPoisonReplay.remove(env.eventId());
                }
            } catch (Exception e) {
                results.add(Map.of("id", id, "status", "FAILED", "error", e.getMessage()));
            }
        }
        return Map.of("ok", true, "replayed_count", replayed, "results", results);
    }

    @PostMapping("/internal/test/inject-poison")
    public ResponseEntity<Map<String, Object>> injectPoison(@RequestBody(required = false) Map<String, Object> body, HttpServletRequest req) {
        String storeId = body != null && body.get("store_id") != null ? String.valueOf(body.get("store_id")) : "store-1";
        String productId = body != null && body.get("product_id") != null ? String.valueOf(body.get("product_id")) : "iphone-16";
        String orderId = "ord_poison_" + UUID.randomUUID().toString().substring(0, 8);
        EventEnvelope env = EventEnvelope.of(EventTypes.ORDER_CONFIRMED, storeId, productId, 0,
                String.valueOf(req.getAttribute("correlation_id")), "dlq-test",
                Map.of("order_id", orderId, "user_id", "dlq-test-user", "store_id", storeId,
                        "product_id", productId, "qty", 1, "_poison", true));
        broker.publish(EventTypes.STREAM_EVENTS, env);
        return ResponseEntity.status(202).body(Map.of("ok", true, "event_id", env.eventId(), "order_id", orderId));
    }
}
