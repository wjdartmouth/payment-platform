package com.wjdartmouth.paymentplatform.outbox;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class TransferPostedProjection {
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    public TransferPostedProjection(JdbcTemplate jdbc, ObjectMapper objectMapper) {
        this.jdbc = jdbc;
        this.objectMapper = objectMapper;
    }

    @EventListener
    public void consume(OutboxMessage event) {
        if (!"TransferPosted".equals(event.eventType())) {
            throw new IllegalArgumentException("Unsupported outbox event type: " + event.eventType());
        }
        try {
            JsonNode payload = objectMapper.readTree(event.payload());
            if (!event.id().toString().equals(payload.path("eventId").asText())
                    || !event.aggregateId().toString().equals(payload.path("transferId").asText())
                    || payload.path("schemaVersion").asInt(-1) != 1) {
                throw new IllegalArgumentException("Outbox payload identity or schema version is invalid");
            }
            jdbc.update(
                    """
                    INSERT INTO transfer_posted_projection (event_id, transfer_id, payload)
                    VALUES (?, ?, CAST(? AS jsonb))
                    ON CONFLICT (event_id) DO NOTHING
                    """,
                    event.id(),
                    UUID.fromString(payload.path("transferId").asText()),
                    event.payload());
        } catch (java.io.IOException | IllegalArgumentException exception) {
            throw new IllegalStateException("TransferPosted payload could not be consumed", exception);
        }
    }
}
