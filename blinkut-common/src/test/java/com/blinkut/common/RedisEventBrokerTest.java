package com.blinkut.common;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.connection.stream.*;
import org.springframework.data.redis.core.StreamOperations;

import java.lang.reflect.Proxy;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RedisEventBrokerTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private List<MapRecord<String, Object, Object>> storedRecords;
    private List<String> ackedIds;
    private MapRecord<?, ?, ?> lastAdded;
    private RuntimeException createGroupFailure;
    private Long streamSize;
    private RedisEventBroker broker;

    @SuppressWarnings("unchecked")
    @BeforeEach
    void setUp() {
        storedRecords = new ArrayList<>();
        ackedIds = new ArrayList<>();
        lastAdded = null;
        createGroupFailure = null;
        streamSize = 0L;

        StreamOperations<String, Object, Object> ops = (StreamOperations<String, Object, Object>) Proxy.newProxyInstance(
                StreamOperations.class.getClassLoader(),
                new Class<?>[]{StreamOperations.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "add" -> {
                        if (args.length == 1 && args[0] instanceof MapRecord<?, ?, ?> rec) {
                            lastAdded = rec;
                            yield RecordId.of("1797970123456-0");
                        }
                        yield null;
                    }
                    case "createGroup" -> {
                        if (createGroupFailure != null) throw createGroupFailure;
                        yield "OK";
                    }
                    case "read", "range" -> List.copyOf(storedRecords);
                    case "acknowledge" -> {
                        if (args.length >= 3 && args[2] instanceof RecordId[] ids) {
                            for (RecordId id : ids) ackedIds.add(id.getValue());
                        }
                        yield 1L;
                    }
                    case "size" -> streamSize;
                    default -> throw new UnsupportedOperationException("Unexpected call: " + method.getName());
                }
        );

        broker = new RedisEventBroker(() -> ops);
    }

    @Test
    void redisIdEncodeDecodeRoundTrip() {
        String id = "1797970123456-7";
        long encoded = RedisEventBroker.encodeRedisId(id);
        assertTrue(encoded > 0);
        assertEquals(id, RedisEventBroker.decodeRedisId(encoded));
        assertEquals("1797970123456-0", RedisEventBroker.decodeRedisId(RedisEventBroker.encodeRedisId("1797970123456-0")));
    }

    @Test
    void publishSendsEnvelopeWithPartitionKey() {
        EventEnvelope env = EventEnvelope.of(
                EventTypes.INVENTORY_RESERVED, "store-1", "iphone-16", 4L, "cid-1", "inventory-service",
                Map.of("qty", 1)
        );
        broker.publish(EventTypes.STREAM_EVENTS, env);

        assertNotNull(lastAdded);
        assertEquals(EventTypes.STREAM_EVENTS, lastAdded.getStream());
        assertEquals(env.eventId(), lastAdded.getValue().get("event_id"));
        assertEquals(EventTypes.INVENTORY_RESERVED, lastAdded.getValue().get("event_type"));
        assertEquals("iphone-16", lastAdded.getValue().get("partition_key"));
        assertNotNull(lastAdded.getValue().get("payload"));
    }

    @Test
    void ensureGroupIgnoresBusyGroupAndRethrowsOtherErrors() {
        createGroupFailure = new RuntimeException("BUSYGROUP Consumer Group name already exists");
        assertDoesNotThrow(() -> broker.ensureGroup(EventTypes.STREAM_EVENTS, "catalog-cg"));

        createGroupFailure = new RuntimeException("WRONGTYPE Operation against a key");
        assertThrows(RuntimeException.class, () -> broker.ensureGroup(EventTypes.STREAM_EVENTS, "catalog-cg"));
    }

    @Test
    void readGroupAndAckRoundTrip() throws Exception {
        EventEnvelope env = EventEnvelope.of(
                EventTypes.ORDER_CONFIRMED, "store-1", "ps5-slim", 9L, "cid-2", "checkout-service",
                Map.of("order_id", "ord_1")
        );
        String redisId = "1797970123999-3";
        storedRecords.add(StreamRecords.newRecord()
                .in(EventTypes.STREAM_EVENTS)
                .withId(RecordId.of(redisId))
                .ofMap(Map.of("payload", MAPPER.writeValueAsString(env))));

        List<EventBroker.StreamMessage> msgs = broker.readGroup(EventTypes.STREAM_EVENTS, "notification-cg", 20);
        assertEquals(1, msgs.size());
        assertEquals(env.eventId(), msgs.get(0).envelope().eventId());

        broker.ack(EventTypes.STREAM_EVENTS, "notification-cg", msgs.get(0).id());
        assertEquals(List.of(redisId), ackedIds);
    }

    @Test
    void readAllAndStatsDelegateToRedisStreamOps() throws Exception {
        EventEnvelope env = EventEnvelope.of(
                EventTypes.INVENTORY_SEEDED, "store-2", "airpods-pro", 1L, "cid-3", "inventory-service",
                Map.of("available", 50)
        );
        storedRecords.add(StreamRecords.newRecord()
                .in(EventTypes.STREAM_EVENTS)
                .withId(RecordId.of("1797970124000-0"))
                .ofMap(Map.of("payload", MAPPER.writeValueAsString(env))));
        streamSize = 42L;

        List<EventBroker.StreamMessage> all = broker.readAll(EventTypes.STREAM_EVENTS, 100);
        assertEquals(1, all.size());
        assertEquals("airpods-pro", all.get(0).envelope().productId());

        Map<String, Object> stats = broker.stats(EventTypes.STREAM_EVENTS);
        assertEquals("redis-streams", stats.get("backend"));
        assertEquals(42L, stats.get("total_messages"));
    }

    @Test
    void eventBrokerDelegatesToRedisWhenProvided() {
        EventBroker wrapper = new EventBroker(null, broker);
        assertTrue(wrapper.isRedisBacked());
        streamSize = 5L;
        assertEquals("redis-streams", wrapper.stats(EventTypes.STREAM_EVENTS).get("backend"));
        assertEquals(5L, wrapper.stats(EventTypes.STREAM_EVENTS).get("total_messages"));
    }
}
