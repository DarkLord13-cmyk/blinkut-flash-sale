package com.blinkut.common;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;

public record EventEnvelope(
        @JsonProperty("event_id") String eventId,
        @JsonProperty("schema_version") String schemaVersion,
        @JsonProperty("event_type") String eventType,
        @JsonProperty("partition_key") String partitionKey,
        @JsonProperty("store_id") String storeId,
        @JsonProperty("product_id") String productId,
        @JsonProperty("product_seq") long productSeq,
        @JsonProperty("correlation_id") String correlationId,
        @JsonProperty("source") String source,
        @JsonProperty("occurred_at") String occurredAt,
        @JsonProperty("payload") Map<String, Object> payload
) {
    public static EventEnvelope of(String eventType, String storeId, String productId, long productSeq,
                                   String correlationId, String source, Map<String, Object> payload) {
        return new EventEnvelope(
                UUID.randomUUID().toString(),
                "1.0",
                eventType,
                (productId != null && !productId.isBlank()) ? productId : (storeId != null ? storeId : "global"),
                storeId,
                productId,
                productSeq,
                (correlationId == null || correlationId.isBlank()) ? UUID.randomUUID().toString() : correlationId,
                source,
                Instant.now().toString(),
                payload
        );
    }
}
