package com.wjdartmouth.paymentplatform.outbox;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
public class OutboxPublisher {
    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final ApplicationEventPublisher events;
    private final MeterRegistry meters;
    private final int batchSize;
    private final int maxAttempts;

    public OutboxPublisher(
            JdbcTemplate jdbc,
            TransactionTemplate transactions,
            ApplicationEventPublisher events,
            MeterRegistry meters,
            @Value("${payment.outbox.batch-size:25}") int batchSize,
            @Value("${payment.outbox.max-attempts:8}") int maxAttempts) {
        this.jdbc = jdbc;
        this.transactions = transactions;
        this.events = events;
        this.meters = meters;
        this.batchSize = Math.max(1, batchSize);
        this.maxAttempts = Math.max(1, maxAttempts);
    }

    @Scheduled(fixedDelayString = "${payment.outbox.poll-interval-ms:1000}")
    public void publishDueEvents() {
        List<OutboxMessage> batch = transactions.execute(status -> claimBatch());
        if (batch == null) {
            return;
        }
        for (OutboxMessage message : batch) {
            try {
                transactions.executeWithoutResult(status -> {
                    events.publishEvent(message);
                    jdbc.update(
                            "UPDATE outbox_events SET published_at = CURRENT_TIMESTAMP, lease_until = NULL, last_error = NULL WHERE id = ?",
                            message.id());
                });
                meters.counter("payment.outbox.published", "event_type", message.eventType()).increment();
            } catch (RuntimeException exception) {
                recordFailure(message, exception);
            }
        }
    }

    private List<OutboxMessage> claimBatch() {
        return jdbc.query(
                """
                WITH candidates AS (
                    SELECT id
                    FROM outbox_events
                    WHERE published_at IS NULL
                      AND dead_lettered_at IS NULL
                      AND next_attempt_at <= CURRENT_TIMESTAMP
                      AND (lease_until IS NULL OR lease_until < CURRENT_TIMESTAMP)
                    ORDER BY created_at, id
                    FOR UPDATE SKIP LOCKED
                    LIMIT ?
                )
                UPDATE outbox_events AS event
                SET lease_until = CURRENT_TIMESTAMP + INTERVAL '30 seconds',
                    attempt_count = event.attempt_count + 1
                FROM candidates
                WHERE event.id = candidates.id
                RETURNING event.id, event.aggregate_id, event.event_type,
                          event.payload::text AS payload, event.attempt_count
                """,
                (rs, rowNum) -> new OutboxMessage(
                        rs.getObject("id", UUID.class),
                        rs.getObject("aggregate_id", UUID.class),
                        rs.getString("event_type"),
                        rs.getString("payload"),
                        rs.getInt("attempt_count")),
                batchSize);
    }

    private void recordFailure(OutboxMessage message, RuntimeException exception) {
        boolean deadLetter = message.attemptCount() >= maxAttempts;
        long delaySeconds = Math.min(3600, 1L << Math.min(message.attemptCount(), 12));
        String error = exception.getClass().getSimpleName() + ": "
                + String.valueOf(exception.getMessage()).replaceAll("[\\r\\n\\t]", " ");
        if (error.length() > 500) {
            error = error.substring(0, 500);
        }
        final String lastError = error;
        transactions.executeWithoutResult(status -> jdbc.update(
                """
                UPDATE outbox_events
                SET lease_until = NULL,
                    next_attempt_at = CASE WHEN ? THEN next_attempt_at
                        ELSE CURRENT_TIMESTAMP + make_interval(secs => ?::double precision) END,
                    dead_lettered_at = CASE WHEN ? THEN CURRENT_TIMESTAMP ELSE NULL END,
                    last_error = ?
                WHERE id = ? AND published_at IS NULL
                """,
                deadLetter,
                delaySeconds,
                deadLetter,
                lastError,
                message.id()));
        meters.counter("payment.outbox.failed", "event_type", message.eventType()).increment();
        if (deadLetter) {
            meters.counter("payment.outbox.dead_lettered", "event_type", message.eventType()).increment();
            log.error("Outbox event {} reached the retry limit and was dead-lettered", message.id());
        } else {
            log.warn("Outbox event {} failed on attempt {}; retry scheduled in {} seconds",
                    message.id(), message.attemptCount(), delaySeconds);
        }
    }
}
