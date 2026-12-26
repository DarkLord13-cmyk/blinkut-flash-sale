package com.blinkut.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Map;

@Repository
public class OutboxRepository {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final JdbcTemplate jdbc;

    public OutboxRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(EventEnvelope env) {
        try {
            jdbc.update("""
                    INSERT INTO outbox (event_id, event_type, partition_key, store_id, product_id, product_seq, correlation_id, payload, published, attempts, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 0, ?)
                    """,
                    env.eventId(), env.eventType(), env.partitionKey(), env.storeId(),
                    env.productId(), env.productSeq(), env.correlationId(),
                    MAPPER.writeValueAsString(env), env.occurredAt());
        } catch (Exception e) {
            throw new IllegalStateException("Outbox insert failed", e);
        }
    }

    public List<OutboxRow> fetchUnpublished(int limit) {
        return jdbc.query("SELECT id, event_id, event_type, payload FROM outbox WHERE published = 0 ORDER BY id ASC LIMIT ?",
                (rs, i) -> new OutboxRow(rs.getLong("id"), rs.getString("event_id"), rs.getString("event_type"), rs.getString("payload")),
                limit);
    }

    /**
     * Fetches unpublished rows scoped to one service's event-type prefix (e.g. {@code "inventory."}
     * or {@code "order."}) so multiple services sharing one database never race to double-publish
     * the same outbox row. Uses {@code FOR UPDATE SKIP LOCKED} on PostgreSQL for multi-replica safety.
     */
    public List<OutboxRow> fetchUnpublishedByPrefix(String eventTypePrefix, int limit, boolean skipLocked) {
        String sql = skipLocked
                ? """
                  SELECT id, event_id, event_type, payload FROM outbox
                  WHERE published = 0 AND event_type LIKE ?
                  ORDER BY id ASC LIMIT ? FOR UPDATE SKIP LOCKED
                  """
                : """
                  SELECT id, event_id, event_type, payload FROM outbox
                  WHERE published = 0 AND event_type LIKE ?
                  ORDER BY id ASC LIMIT ?
                  """;
        return jdbc.query(sql,
                (rs, i) -> new OutboxRow(rs.getLong("id"), rs.getString("event_id"), rs.getString("event_type"), rs.getString("payload")),
                eventTypePrefix + "%", limit);
    }

    public void markPublished(long id, String publishedAt) {
        jdbc.update("UPDATE outbox SET published = 1, published_at = ? WHERE id = ?", publishedAt, id);
    }

    public void markAttempt(long id) {
        jdbc.update("UPDATE outbox SET attempts = attempts + 1 WHERE id = ?", id);
    }

    public Map<String, Long> stats() {
        Long pending = jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE published = 0", Long.class);
        Long published = jdbc.queryForObject("SELECT COUNT(*) FROM outbox WHERE published = 1", Long.class);
        return Map.of("pending", pending == null ? 0 : pending, "published", published == null ? 0 : published);
    }

    public EventEnvelope parse(String json) {
        try {
            return MAPPER.readValue(json, EventEnvelope.class);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to deserialize outbox envelope", e);
        }
    }

    public record OutboxRow(long id, String eventId, String eventType, String payload) {}
}
