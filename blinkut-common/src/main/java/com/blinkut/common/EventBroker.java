package com.blinkut.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;

/**
 * Durable event stream backbone:
 *  - Append-only log with monotonic IDs
 *  - Partition key = product_id (preserves strict FIFO ordering per product)
 *  - Independent consumer groups with durable offset ACKs
 *  - Full replay from offset 0
 *
 * Delegates to {@link RedisEventBroker} (Spring Data Redis Streams) when {@code BROKER_MODE=redis},
 * and falls back to the portable JDBC stream log otherwise.
 */
@Component
public class EventBroker {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final JdbcTemplate jdbc;
    private final RedisEventBroker redisBroker;

    public EventBroker(JdbcTemplate jdbc) {
        this(jdbc, null);
    }

    @Autowired
    public EventBroker(JdbcTemplate jdbc, @Autowired(required = false) RedisEventBroker redisBroker) {
        this.jdbc = jdbc;
        this.redisBroker = redisBroker;
    }

    public boolean isRedisBacked() {
        return redisBroker != null;
    }

    public void publish(String streamName, EventEnvelope env) {
        if (redisBroker != null) {
            redisBroker.publish(streamName, env);
            return;
        }
        try {
            String json = MAPPER.writeValueAsString(env);
            jdbc.update("""
                    INSERT INTO event_stream (stream_name, event_id, partition_key, event_type, envelope, created_at)
                    VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT DO NOTHING
                    """, streamName, env.eventId(), env.partitionKey(), env.eventType(), json, Instant.now().toString());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to publish event " + env.eventId(), e);
        }
    }

    public void ensureGroup(String streamName, String consumerGroup) {
        if (redisBroker != null) {
            redisBroker.ensureGroup(streamName, consumerGroup);
            return;
        }
        jdbc.update("""
                INSERT INTO consumer_offsets (consumer_group, stream_name, last_id, updated_at)
                VALUES (?, ?, 0, ?) ON CONFLICT DO NOTHING
                """, consumerGroup, streamName, Instant.now().toString());
    }

    public List<StreamMessage> readGroup(String streamName, String consumerGroup, int limit) {
        if (redisBroker != null) {
            return redisBroker.readGroup(streamName, consumerGroup, limit);
        }
        ensureGroup(streamName, consumerGroup);
        Long lastId = jdbc.queryForObject(
                "SELECT last_id FROM consumer_offsets WHERE consumer_group = ? AND stream_name = ?",
                Long.class, consumerGroup, streamName);
        long after = lastId == null ? 0L : lastId;
        return jdbc.query("""
                SELECT id, envelope FROM event_stream
                WHERE stream_name = ? AND id > ?
                ORDER BY id ASC LIMIT ?
                """, (rs, i) -> {
            try {
                return new StreamMessage(rs.getLong("id"), MAPPER.readValue(rs.getString("envelope"), EventEnvelope.class));
            } catch (Exception e) {
                throw new IllegalStateException("Bad event envelope", e);
            }
        }, streamName, after, limit);
    }

    public void ack(String streamName, String consumerGroup, long messageId) {
        if (redisBroker != null) {
            redisBroker.ack(streamName, consumerGroup, messageId);
            return;
        }
        jdbc.update("""
                UPDATE consumer_offsets
                SET last_id = CASE WHEN last_id < ? THEN ? ELSE last_id END, updated_at = ?
                WHERE consumer_group = ? AND stream_name = ?
                """, messageId, messageId, Instant.now().toString(), consumerGroup, streamName);
    }

    public void resetGroupOffset(String streamName, String consumerGroup, long toId) {
        if (redisBroker != null) {
            redisBroker.resetGroupOffset(streamName, consumerGroup, toId);
            return;
        }
        ensureGroup(streamName, consumerGroup);
        jdbc.update("""
                UPDATE consumer_offsets SET last_id = ?, updated_at = ?
                WHERE consumer_group = ? AND stream_name = ?
                """, toId, Instant.now().toString(), consumerGroup, streamName);
    }

    public List<StreamMessage> readAll(String streamName, int limit) {
        if (redisBroker != null) {
            return redisBroker.readAll(streamName, limit);
        }
        return jdbc.query("""
                SELECT id, envelope FROM event_stream
                WHERE stream_name = ? ORDER BY id ASC LIMIT ?
                """, (rs, i) -> {
            try {
                return new StreamMessage(rs.getLong("id"), MAPPER.readValue(rs.getString("envelope"), EventEnvelope.class));
            } catch (Exception e) {
                throw new IllegalStateException("Bad event envelope", e);
            }
        }, streamName, limit);
    }

    public Map<String, Object> stats(String streamName) {
        if (redisBroker != null) {
            return redisBroker.stats(streamName);
        }
        Long maxId = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM event_stream WHERE stream_name = ?", Long.class, streamName);
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM event_stream WHERE stream_name = ?", Long.class, streamName);
        long latest = maxId == null ? 0L : maxId;
        List<Map<String, Object>> groups = jdbc.query(
                "SELECT consumer_group, last_id, updated_at FROM consumer_offsets WHERE stream_name = ?",
                (rs, i) -> {
                    long last = rs.getLong("last_id");
                    Map<String, Object> g = new LinkedHashMap<>();
                    g.put("consumer_group", rs.getString("consumer_group"));
                    g.put("last_id", last);
                    g.put("lag", Math.max(0, latest - last));
                    g.put("updated_at", rs.getString("updated_at"));
                    return g;
                }, streamName);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stream", streamName);
        out.put("total_messages", total == null ? 0 : total);
        out.put("latest_id", latest);
        out.put("groups", groups);
        return out;
    }

    public record StreamMessage(long id, EventEnvelope envelope) {}
}
