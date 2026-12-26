package com.blinkut.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.Limit;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StreamOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;

import java.util.*;
import java.util.function.Supplier;

/**
 * Redis Streams event broker powered by Spring Data Redis (`XADD`, `XGROUP CREATE`,
 * `XREADGROUP`, `XACK`, `XRANGE`, `XLEN`). Activated when `BROKER_MODE=redis`.
 */
@Component
@ConditionalOnProperty(name = "BROKER_MODE", havingValue = "redis")
public class RedisEventBroker {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int SEQ_BITS = 12;
    private static final long SEQ_MASK = (1L << SEQ_BITS) - 1L;

    private final Supplier<StreamOperations<String, Object, Object>> opsSupplier;
    private final String consumerName;

    @Autowired
    public RedisEventBroker(StringRedisTemplate redis) {
        this(redis::opsForStream);
    }

    RedisEventBroker(Supplier<StreamOperations<String, Object, Object>> opsSupplier) {
        this.opsSupplier = opsSupplier;
        this.consumerName = "worker-" + ProcessHandle.current().pid();
    }

    public void publish(String streamName, EventEnvelope env) {
        try {
            String json = MAPPER.writeValueAsString(env);
            Map<String, String> fields = new LinkedHashMap<>();
            fields.put("event_id", env.eventId());
            fields.put("event_type", env.eventType());
            fields.put("partition_key", env.partitionKey());
            fields.put("payload", json);
            MapRecord<String, String, String> record = StreamRecords.string(fields).withStreamKey(streamName);
            streamOps().add(record);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to publish event to Redis Stream: " + env.eventId(), e);
        }
    }

    public void ensureGroup(String streamName, String consumerGroup) {
        try {
            streamOps().createGroup(streamName, ReadOffset.from("0-0"), consumerGroup);
        } catch (RuntimeException e) {
            String msg = String.valueOf(e.getMessage());
            Throwable cause = e.getCause();
            String causeMsg = cause == null ? "" : String.valueOf(cause.getMessage());
            if (!msg.contains("BUSYGROUP") && !causeMsg.contains("BUSYGROUP")) {
                throw e;
            }
        }
    }

    public List<EventBroker.StreamMessage> readGroup(String streamName, String consumerGroup, int limit) {
        ensureGroup(streamName, consumerGroup);
        StreamReadOptions opts = StreamReadOptions.empty().count(limit);
        @SuppressWarnings("unchecked")
        List<MapRecord<String, Object, Object>> records = streamOps().read(
                Consumer.from(consumerGroup, consumerName),
                opts,
                StreamOffset.create(streamName, ReadOffset.lastConsumed())
        );
        return toStreamMessages(records);
    }

    public void ack(String streamName, String consumerGroup, long messageId) {
        streamOps().acknowledge(streamName, consumerGroup, RecordId.of(decodeRedisId(messageId)));
    }

    public void resetGroupOffset(String streamName, String consumerGroup, long toId) {
        ensureGroup(streamName, consumerGroup);
        // Spring Data Redis does not expose XGROUP SETID directly across all versions;
        // replay callers should readAll() from '-' to '+' or recreate the consumer group.
    }

    public List<EventBroker.StreamMessage> readAll(String streamName, int limit) {
        List<MapRecord<String, Object, Object>> records = streamOps().range(
                streamName,
                Range.unbounded(),
                Limit.limit().count(limit)
        );
        return toStreamMessages(records);
    }

    public Map<String, Object> stats(String streamName) {
        Long size = streamOps().size(streamName);
        List<Map<String, Object>> groupList = new ArrayList<>();
        try {
            StreamInfo.XInfoGroups groups = streamOps().groups(streamName);
            if (groups != null) {
                for (StreamInfo.XInfoGroup g : groups) {
                    Map<String, Object> gm = new LinkedHashMap<>();
                    gm.put("consumer_group", g.groupName());
                    gm.put("consumers", g.consumerCount());
                    gm.put("pending", g.pendingCount());
                    gm.put("last_delivered_id", g.lastDeliveredId());
                    Object rawLag = g.getRaw().get("lag");
                    long lag = rawLag instanceof Number n ? n.longValue()
                            : (rawLag != null ? Long.parseLong(String.valueOf(rawLag)) : (g.pendingCount() == null ? 0L : g.pendingCount()));
                    gm.put("lag", lag);
                    groupList.add(gm);
                }
            }
        } catch (Exception ignored) {
            // Stream may not exist yet or group info unsupported in stub/Redis version
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("stream", streamName);
        out.put("backend", "redis-streams");
        out.put("total_messages", size == null ? 0L : size);
        out.put("groups", groupList);
        return out;
    }

    private StreamOperations<String, Object, Object> streamOps() {
        return opsSupplier.get();
    }

    private List<EventBroker.StreamMessage> toStreamMessages(List<MapRecord<String, Object, Object>> records) {
        if (records == null || records.isEmpty()) return List.of();
        List<EventBroker.StreamMessage> out = new ArrayList<>(records.size());
        for (MapRecord<String, Object, Object> rec : records) {
            Object payload = rec.getValue().get("payload");
            if (payload == null) continue;
            try {
                EventEnvelope env = MAPPER.readValue(String.valueOf(payload), EventEnvelope.class);
                out.add(new EventBroker.StreamMessage(encodeRedisId(rec.getId().getValue()), env));
            } catch (Exception e) {
                throw new IllegalStateException("Bad Redis Stream event envelope for id=" + rec.getId(), e);
            }
        }
        return out;
    }

    /**
     * Losslessly packs a Redis Stream ID ({@code <millis>-<seq>}, seq &lt; 4096) into a positive signed long.
     */
    public static long encodeRedisId(String redisId) {
        String[] parts = redisId.split("-");
        long ms = Long.parseLong(parts[0]);
        long seq = parts.length > 1 ? Long.parseLong(parts[1]) : 0L;
        return (ms << SEQ_BITS) | (seq & SEQ_MASK);
    }

    public static String decodeRedisId(long encoded) {
        long ms = encoded >>> SEQ_BITS;
        long seq = encoded & SEQ_MASK;
        return ms + "-" + seq;
    }
}
