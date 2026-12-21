package com.wjdartmouth.paymentplatform.outbox;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.UUID;

import com.wjdartmouth.paymentplatform.transfer.TransferResponse;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Week 3 checks for outbox delivery, consumer deduplication, retry delay,
 * lease expiry, and dead-letter recovery on disposable PostgreSQL.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "payment.outbox.poll-interval-ms=3600000",
                "payment.outbox.max-attempts=8"
        })
class OutboxDeliveryTests {
    private static final int MAX_ATTEMPTS = 8;
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7");

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void postgresql(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @LocalServerPort
    private int port;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private OutboxPublisher publisher;

    @Autowired
    private TransferPostedProjection projection;

    @Autowired
    private MeterRegistry meters;

    @BeforeEach
    void isolateUnpublishedOutboxRows() {
        jdbc.update(
                """
                UPDATE outbox_events
                SET published_at = COALESCE(published_at, CURRENT_TIMESTAMP),
                    lease_until = NULL
                WHERE published_at IS NULL
                """);
    }

    @Test
    @DisplayName("A posted transfer is published once into transfer_posted_projection")
    void postedTransferProducesOneProjectionAndPublishesOutboxEvent() {
        TransferResponse transfer = postTransfer();
        OutboxRow before = outboxFor(transfer.transferId());
        assertThat(before.publishedAt()).isNull();
        assertThat(before.attemptCount()).isZero();
        assertThat(projectionCount(transfer.transferId())).isZero();

        double publishedBefore = publishedCount();
        publisher.publishDueEvents();

        OutboxRow after = outboxById(before.id());
        assertThat(after.publishedAt()).isNotNull();
        assertThat(after.leaseUntil()).isNull();
        assertThat(after.lastError()).isNull();
        assertThat(after.deadLetteredAt()).isNull();
        assertThat(after.attemptCount()).isEqualTo(1);
        assertThat(projectionCount(transfer.transferId())).isEqualTo(1);
        assertThat(projectionEventId(transfer.transferId())).isEqualTo(before.id());
        assertThat(publishedCount()).isEqualTo(publishedBefore + 1.0);

        publisher.publishDueEvents();
        assertThat(projectionCount(transfer.transferId())).isEqualTo(1);
        assertThat(outboxById(before.id()).publishedAt()).isEqualTo(after.publishedAt());
        assertThat(publishedCount()).isEqualTo(publishedBefore + 1.0);
    }

    @Test
    @DisplayName("Re-consuming the same TransferPosted event_id keeps one projection row")
    void reconsumingTheSameEventIdDoesNotDuplicateTheProjection() {
        TransferResponse transfer = postTransfer();
        OutboxRow event = outboxFor(transfer.transferId());
        publisher.publishDueEvents();
        assertThat(projectionCount(transfer.transferId())).isEqualTo(1);

        OutboxMessage message = new OutboxMessage(
                event.id(),
                transfer.transferId(),
                "TransferPosted",
                event.payload(),
                1);
        projection.consume(message);
        projection.consume(message);
        assertThat(projectionCount(transfer.transferId())).isEqualTo(1);
        assertThat(projectionEventId(transfer.transferId())).isEqualTo(event.id());

        jdbc.update(
                """
                UPDATE outbox_events
                SET published_at = NULL,
                    next_attempt_at = CURRENT_TIMESTAMP,
                    lease_until = NULL,
                    last_error = NULL
                WHERE id = ?
                """,
                event.id());
        publisher.publishDueEvents();

        OutboxRow republished = outboxById(event.id());
        assertThat(republished.publishedAt()).isNotNull();
        assertThat(republished.leaseUntil()).isNull();
        assertThat(republished.lastError()).isNull();
        assertThat(projectionCount(transfer.transferId())).isEqualTo(1);
        assertThat(projectionCountByEvent(event.id())).isEqualTo(1);
    }

    @Test
    @DisplayName("A failing event records retry delay and is not reclaimed early")
    @Timeout(30)
    void failingEventSchedulesExponentialRetryAndIsNotReclaimedEarly() {
        TransferResponse transfer = postTransfer();
        OutboxRow event = outboxFor(transfer.transferId());
        jdbc.update(
                "UPDATE outbox_events SET payload = CAST(? AS jsonb) WHERE id = ?",
                "{\"schemaVersion\":1}",
                event.id());

        double failedBefore = failedCount();
        publisher.publishDueEvents();

        OutboxRow firstFailure = outboxById(event.id());
        assertThat(firstFailure.publishedAt()).isNull();
        assertThat(firstFailure.attemptCount()).isEqualTo(1);
        assertThat(firstFailure.leaseUntil()).isNull();
        assertThat(firstFailure.lastError()).isNotBlank();
        assertThat(firstFailure.deadLetteredAt()).isNull();
        assertThat(firstFailure.retryDelaySeconds()).isBetween(1.0, 3.5);
        assertThat(failedCount()).isEqualTo(failedBefore + 1.0);
        assertThat(projectionCount(transfer.transferId())).isZero();

        publisher.publishDueEvents();
        OutboxRow skipped = outboxById(event.id());
        assertThat(skipped.attemptCount()).isEqualTo(1);
        assertThat(skipped.publishedAt()).isNull();
        assertThat(skipped.lastError()).isEqualTo(firstFailure.lastError());
        assertThat(failedCount()).isEqualTo(failedBefore + 1.0);

        jdbc.update(
                "UPDATE outbox_events SET next_attempt_at = CURRENT_TIMESTAMP WHERE id = ?",
                event.id());
        publisher.publishDueEvents();

        OutboxRow secondFailure = outboxById(event.id());
        assertThat(secondFailure.attemptCount()).isEqualTo(2);
        assertThat(secondFailure.leaseUntil()).isNull();
        assertThat(secondFailure.lastError()).isNotBlank();
        assertThat(secondFailure.retryDelaySeconds()).isBetween(3.0, 5.5);
        assertThat(failedCount()).isEqualTo(failedBefore + 2.0);
        assertThat(projectionCount(transfer.transferId())).isZero();
    }

    @Test
    @DisplayName("An active lease is skipped and an expired lease is recovered")
    void activeLeaseIsSkippedAndExpiredLeaseIsRecovered() {
        TransferResponse transfer = postTransfer();
        OutboxRow event = outboxFor(transfer.transferId());
        jdbc.update(
                """
                UPDATE outbox_events
                SET lease_until = CURRENT_TIMESTAMP + INTERVAL '30 seconds',
                    attempt_count = 1
                WHERE id = ?
                """,
                event.id());

        publisher.publishDueEvents();
        OutboxRow leased = outboxById(event.id());
        assertThat(leased.publishedAt()).isNull();
        assertThat(leased.attemptCount()).isEqualTo(1);
        assertThat(leased.leaseUntil()).isAfter(OffsetDateTime.now());
        assertThat(projectionCount(transfer.transferId())).isZero();

        jdbc.update(
                """
                UPDATE outbox_events
                SET lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second'
                WHERE id = ?
                """,
                event.id());
        publisher.publishDueEvents();

        OutboxRow recovered = outboxById(event.id());
        assertThat(recovered.publishedAt()).isNotNull();
        assertThat(recovered.leaseUntil()).isNull();
        assertThat(recovered.lastError()).isNull();
        assertThat(recovered.attemptCount()).isEqualTo(2);
        assertThat(projectionCount(transfer.transferId())).isEqualTo(1);
    }

    @Test
    @DisplayName("Max attempts dead-letter the event; runbook recovery publishes a fixed payload")
    @Timeout(30)
    void deadLetterThenRunbookRecoveryPublishesAFixedPayload() {
        TransferResponse transfer = postTransfer();
        OutboxRow event = outboxFor(transfer.transferId());
        String originalPayload = event.payload();
        jdbc.update(
                "UPDATE outbox_events SET event_type = ? WHERE id = ?",
                "UnsupportedDemoEvent",
                event.id());

        double failedBefore = failedCount();
        double deadLetteredBefore = deadLetteredCount("UnsupportedDemoEvent");
        failUntilDeadLetter(event.id());

        OutboxRow dead = outboxById(event.id());
        assertThat(dead.attemptCount()).isEqualTo(MAX_ATTEMPTS);
        assertThat(dead.deadLetteredAt()).isNotNull();
        assertThat(dead.publishedAt()).isNull();
        assertThat(dead.leaseUntil()).isNull();
        assertThat(dead.lastError()).isNotBlank();
        assertThat(failedCount()).isEqualTo(failedBefore + MAX_ATTEMPTS);
        assertThat(deadLetteredCount("UnsupportedDemoEvent")).isEqualTo(deadLetteredBefore + 1.0);
        assertThat(projectionCount(transfer.transferId())).isZero();

        publisher.publishDueEvents();
        OutboxRow skipped = outboxById(event.id());
        assertThat(skipped.attemptCount()).isEqualTo(MAX_ATTEMPTS);
        assertThat(skipped.deadLetteredAt()).isEqualTo(dead.deadLetteredAt());
        assertThat(skipped.publishedAt()).isNull();
        assertThat(deadLetteredCount("UnsupportedDemoEvent")).isEqualTo(deadLetteredBefore + 1.0);

        jdbc.update(
                """
                UPDATE outbox_events
                SET event_type = 'TransferPosted',
                    payload = CAST(? AS jsonb)
                WHERE id = ?
                """,
                originalPayload,
                event.id());
        recoverDeadLetter(event.id());

        OutboxRow recovered = outboxById(event.id());
        assertThat(recovered.deadLetteredAt()).isNull();
        assertThat(recovered.lastError()).isNull();
        assertThat(recovered.leaseUntil()).isNull();
        assertThat(recovered.attemptCount()).isEqualTo(MAX_ATTEMPTS);

        double publishedBefore = publishedCount();
        publisher.publishDueEvents();

        OutboxRow published = outboxById(event.id());
        assertThat(published.publishedAt()).isNotNull();
        assertThat(published.deadLetteredAt()).isNull();
        assertThat(published.leaseUntil()).isNull();
        assertThat(published.lastError()).isNull();
        assertThat(published.attemptCount()).isEqualTo(MAX_ATTEMPTS + 1);
        assertThat(projectionCount(transfer.transferId())).isEqualTo(1);
        assertThat(publishedCount()).isEqualTo(publishedBefore + 1.0);
    }

    @Test
    @DisplayName("Runbook recovery of a still-bad event dead-letters again on the next failure")
    @Timeout(30)
    void runbookRecoveryOfAStillBadEventDeadLettersAgain() {
        TransferResponse transfer = postTransfer();
        OutboxRow event = outboxFor(transfer.transferId());
        jdbc.update(
                "UPDATE outbox_events SET payload = CAST(? AS jsonb) WHERE id = ?",
                "{\"not\":\"a-transfer-event\"}",
                event.id());

        failUntilDeadLetter(event.id());
        assertThat(outboxById(event.id()).attemptCount()).isEqualTo(MAX_ATTEMPTS);

        recoverDeadLetter(event.id());
        OutboxRow ready = outboxById(event.id());
        assertThat(ready.deadLetteredAt()).isNull();
        assertThat(ready.attemptCount()).isEqualTo(MAX_ATTEMPTS);

        double failedBefore = failedCount();
        double deadLetteredBefore = deadLetteredCount("TransferPosted");
        publisher.publishDueEvents();

        OutboxRow again = outboxById(event.id());
        assertThat(again.publishedAt()).isNull();
        assertThat(again.attemptCount()).isEqualTo(MAX_ATTEMPTS + 1);
        assertThat(again.deadLetteredAt()).isNotNull();
        assertThat(again.leaseUntil()).isNull();
        assertThat(again.lastError()).isNotBlank();
        assertThat(failedCount()).isEqualTo(failedBefore + 1.0);
        assertThat(deadLetteredCount("TransferPosted")).isEqualTo(deadLetteredBefore + 1.0);
        assertThat(projectionCount(transfer.transferId())).isZero();

        publisher.publishDueEvents();
        assertThat(outboxById(event.id()).attemptCount()).isEqualTo(MAX_ATTEMPTS + 1);
        assertThat(outboxById(event.id()).publishedAt()).isNull();
    }

    private void failUntilDeadLetter(UUID eventId) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            publisher.publishDueEvents();
            OutboxRow row = outboxById(eventId);
            assertThat(row.attemptCount()).isEqualTo(attempt);
            assertThat(row.publishedAt()).isNull();
            assertThat(row.leaseUntil()).isNull();
            assertThat(row.lastError()).isNotBlank();
            if (attempt < MAX_ATTEMPTS) {
                assertThat(row.deadLetteredAt()).isNull();
                jdbc.update(
                        "UPDATE outbox_events SET next_attempt_at = CURRENT_TIMESTAMP WHERE id = ?",
                        eventId);
            }
        }
    }

    private void recoverDeadLetter(UUID eventId) {
        jdbc.update(
                """
                UPDATE outbox_events
                SET dead_lettered_at = NULL,
                    last_error = NULL,
                    next_attempt_at = CURRENT_TIMESTAMP,
                    lease_until = NULL
                WHERE id = ? AND published_at IS NULL
                """,
                eventId);
    }

    private TransferResponse postTransfer() {
        UUID source = insertAccount(10_000);
        UUID destination = insertAccount(1_000);
        String json = """
                {"sourceAccountId":"%s","destinationAccountId":"%s","amountMinor":250,"currency":"USD"}
                """.formatted(source, destination);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + "/v1/transfers"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", "outbox-" + source)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(response.body()).isEqualTo(201);
            return objectMapper.readValue(response.body(), TransferResponse.class);
        } catch (IOException exception) {
            throw new AssertionError("HTTP request failed", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("HTTP request was interrupted", exception);
        }
    }

    private UUID insertAccount(long balanceMinor) {
        UUID accountId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO accounts (id, currency, balance_minor, opening_balance_minor)
                VALUES (?, 'USD', ?, ?)
                """,
                accountId, balanceMinor, balanceMinor);
        return accountId;
    }

    private OutboxRow outboxFor(UUID transferId) {
        return jdbc.queryForObject(
                """
                SELECT id, payload::text AS payload, attempt_count, published_at, lease_until,
                       next_attempt_at, dead_lettered_at, last_error,
                       EXTRACT(EPOCH FROM (next_attempt_at - CURRENT_TIMESTAMP)) AS retry_delay_seconds
                FROM outbox_events
                WHERE aggregate_id = ? AND event_type = 'TransferPosted'
                """,
                (rs, rowNum) -> mapOutbox(rs),
                transferId);
    }

    private OutboxRow outboxById(UUID eventId) {
        return jdbc.queryForObject(
                """
                SELECT id, payload::text AS payload, attempt_count, published_at, lease_until,
                       next_attempt_at, dead_lettered_at, last_error,
                       EXTRACT(EPOCH FROM (next_attempt_at - CURRENT_TIMESTAMP)) AS retry_delay_seconds
                FROM outbox_events
                WHERE id = ?
                """,
                (rs, rowNum) -> mapOutbox(rs),
                eventId);
    }

    private OutboxRow mapOutbox(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new OutboxRow(
                rs.getObject("id", UUID.class),
                rs.getString("payload"),
                rs.getInt("attempt_count"),
                rs.getObject("published_at", OffsetDateTime.class),
                rs.getObject("lease_until", OffsetDateTime.class),
                rs.getObject("next_attempt_at", OffsetDateTime.class),
                rs.getObject("dead_lettered_at", OffsetDateTime.class),
                rs.getString("last_error"),
                rs.getDouble("retry_delay_seconds"));
    }

    private long projectionCount(UUID transferId) {
        Number value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM transfer_posted_projection WHERE transfer_id = ?",
                Number.class,
                transferId);
        assertThat(value).isNotNull();
        return value.longValue();
    }

    private long projectionCountByEvent(UUID eventId) {
        Number value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM transfer_posted_projection WHERE event_id = ?",
                Number.class,
                eventId);
        assertThat(value).isNotNull();
        return value.longValue();
    }

    private UUID projectionEventId(UUID transferId) {
        return jdbc.queryForObject(
                "SELECT event_id FROM transfer_posted_projection WHERE transfer_id = ?",
                UUID.class,
                transferId);
    }

    private double publishedCount() {
        return meters.counter("payment.outbox.published", "event_type", "TransferPosted").count();
    }

    private double failedCount() {
        return meters.counter("payment.outbox.failed", "event_type", "TransferPosted").count()
                + meters.counter("payment.outbox.failed", "event_type", "UnsupportedDemoEvent").count();
    }

    private double deadLetteredCount(String eventType) {
        return meters.counter("payment.outbox.dead_lettered", "event_type", eventType).count();
    }

    private record OutboxRow(
            UUID id,
            String payload,
            int attemptCount,
            OffsetDateTime publishedAt,
            OffsetDateTime leaseUntil,
            OffsetDateTime nextAttemptAt,
            OffsetDateTime deadLetteredAt,
            String lastError,
            double retryDelaySeconds) {
    }
}
