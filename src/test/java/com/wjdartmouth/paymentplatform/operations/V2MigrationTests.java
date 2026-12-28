package com.wjdartmouth.paymentplatform.operations;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import com.wjdartmouth.paymentplatform.outbox.OutboxPublisher;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationVersion;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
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
 * Week 4 check that Flyway V2 upgrades a representative pre-existing V1
 * database, backfills opening balances, and leaves reconciliation balanced.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "payment.outbox.poll-interval-ms=3600000"
        })
class V2MigrationTests {
    private static final UUID SEEDED_SOURCE = UUID.fromString("8b8e8e7e-6bb1-4a3e-8ac4-96a220000001");
    private static final UUID SEEDED_DESTINATION = UUID.fromString("8b8e8e7e-6bb1-4a3e-8ac4-96a220000002");
    private static final UUID CUSTOM_SOURCE = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-000000000001");
    private static final UUID CUSTOM_DESTINATION = UUID.fromString("aaaaaaaa-bbbb-4ccc-8ddd-000000000002");
    private static final UUID SEEDED_TRANSFER = UUID.fromString("bbbbbbbb-cccc-4ddd-8eee-000000000001");
    private static final UUID CUSTOM_TRANSFER = UUID.fromString("bbbbbbbb-cccc-4ddd-8eee-000000000002");
    private static final UUID PREEXISTING_EVENT = UUID.fromString("cccccccc-dddd-4eee-8fff-000000000001");
    private static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:18.7");

    static {
        POSTGRES.start();
        migrateToV1();
        populateRepresentativeV1Data();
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

    @Test
    @DisplayName("V2 upgrades a pre-existing V1 database and reconciliation stays balanced")
    void v2MigratesRepresentativeV1DatabaseAndKeepsReconciliationBalanced() {
        List<String> versions = jdbc.query(
                """
                SELECT version
                FROM flyway_schema_history
                WHERE success = TRUE AND version IS NOT NULL
                ORDER BY installed_rank
                """,
                (rs, rowNum) -> rs.getString("version"));
        assertThat(versions).containsExactly("1", "2");

        assertThat(openingBalance(SEEDED_SOURCE)).isEqualTo(100_000);
        assertThat(openingBalance(SEEDED_DESTINATION)).isEqualTo(25_000);
        assertThat(openingBalance(CUSTOM_SOURCE)).isEqualTo(50_000);
        assertThat(openingBalance(CUSTOM_DESTINATION)).isEqualTo(10_000);
        assertThat(balance(SEEDED_SOURCE)).isEqualTo(97_500);
        assertThat(balance(SEEDED_DESTINATION)).isEqualTo(27_500);
        assertThat(balance(CUSTOM_SOURCE)).isEqualTo(48_000);
        assertThat(balance(CUSTOM_DESTINATION)).isEqualTo(12_000);

        assertThat(columnExists("outbox_events", "next_attempt_at")).isTrue();
        assertThat(columnExists("outbox_events", "lease_until")).isTrue();
        assertThat(columnExists("outbox_events", "dead_lettered_at")).isTrue();
        assertThat(columnExists("outbox_events", "last_error")).isTrue();
        assertThat(tableExists("transfer_posted_projection")).isTrue();

        OutboxAfterV2 event = jdbc.queryForObject(
                """
                SELECT id, next_attempt_at IS NOT NULL AS has_next_attempt,
                       lease_until, dead_lettered_at, last_error, attempt_count
                FROM outbox_events
                WHERE id = ?
                """,
                (rs, rowNum) -> new OutboxAfterV2(
                        rs.getObject("id", UUID.class),
                        rs.getBoolean("has_next_attempt"),
                        rs.getObject("lease_until"),
                        rs.getObject("dead_lettered_at"),
                        rs.getString("last_error"),
                        rs.getInt("attempt_count")),
                PREEXISTING_EVENT);
        assertThat(event).isNotNull();
        assertThat(event.hasNextAttempt()).isTrue();
        assertThat(event.deadLetteredAt()).isNull();

        publisher.publishDueEvents();
        assertThat(queryLong(
                "SELECT COUNT(*) FROM outbox_events WHERE published_at IS NOT NULL")).isEqualTo(2);
        assertThat(queryLong("SELECT COUNT(*) FROM transfer_posted_projection")).isEqualTo(2);
        assertThat(queryLong(
                "SELECT COUNT(*) FROM transfer_posted_projection WHERE transfer_id = ?",
                SEEDED_TRANSFER)).isEqualTo(1);
        assertThat(queryLong(
                "SELECT COUNT(*) FROM transfer_posted_projection WHERE transfer_id = ?",
                CUSTOM_TRANSFER)).isEqualTo(1);

        HttpResult result = get("/v1/operations/reconciliation");
        assertThat(result.status()).as(result.body()).isEqualTo(200);
        ReconciliationResponse report = readReconciliation(result.body());
        assertThat(report.balanced()).isTrue();
        assertThat(report.accountCount()).isEqualTo(4);
        assertThat(report.accountBalanceMismatches()).isZero();
        assertThat(report.transferCount()).isEqualTo(2);
        assertThat(report.transferInvariantViolations()).isZero();
    }

    private static void migrateToV1() {
        Flyway.configure()
                .dataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword())
                .locations("classpath:db/migration")
                .target(MigrationVersion.fromVersion("1"))
                .load()
                .migrate();
    }

    private static void populateRepresentativeV1Data() {
        JdbcTemplate jdbc = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword()));

        assertThat(columnExists(jdbc, "accounts", "opening_balance_minor")).isFalse();
        assertThat(tableExists(jdbc, "transfer_posted_projection")).isFalse();

        jdbc.update(
                "INSERT INTO accounts (id, currency, balance_minor) VALUES (?, 'USD', ?), (?, 'USD', ?)",
                CUSTOM_SOURCE, 50_000, CUSTOM_DESTINATION, 10_000);

        postV1Transfer(jdbc, SEEDED_TRANSFER, SEEDED_SOURCE, SEEDED_DESTINATION, 2_500, 100_000, 25_000);
        postV1Transfer(jdbc, CUSTOM_TRANSFER, CUSTOM_SOURCE, CUSTOM_DESTINATION, 2_000, 50_000, 10_000);

        String payload = "{\"schemaVersion\":1,\"eventId\":\"" + PREEXISTING_EVENT
                + "\",\"eventType\":\"TransferPosted\",\"transferId\":\"" + SEEDED_TRANSFER
                + "\",\"sourceAccountId\":\"" + SEEDED_SOURCE
                + "\",\"destinationAccountId\":\"" + SEEDED_DESTINATION
                + "\",\"amountMinor\":2500,\"currency\":\"USD\"}";
        jdbc.update(
                """
                INSERT INTO outbox_events (id, aggregate_id, event_type, payload, attempt_count)
                VALUES (?, ?, 'TransferPosted', CAST(? AS jsonb), 0)
                """,
                PREEXISTING_EVENT, SEEDED_TRANSFER, payload);
        jdbc.update(
                """
                INSERT INTO outbox_events (id, aggregate_id, event_type, payload, attempt_count)
                VALUES (?, ?, 'TransferPosted', CAST(? AS jsonb), 0)
                """,
                UUID.fromString("cccccccc-dddd-4eee-8fff-000000000002"),
                CUSTOM_TRANSFER,
                "{\"schemaVersion\":1,\"eventId\":\"cccccccc-dddd-4eee-8fff-000000000002\","
                        + "\"eventType\":\"TransferPosted\",\"transferId\":\"" + CUSTOM_TRANSFER
                        + "\",\"sourceAccountId\":\"" + CUSTOM_SOURCE
                        + "\",\"destinationAccountId\":\"" + CUSTOM_DESTINATION
                        + "\",\"amountMinor\":2000,\"currency\":\"USD\"}");
    }

    private static void postV1Transfer(
            JdbcTemplate jdbc,
            UUID transferId,
            UUID source,
            UUID destination,
            long amountMinor,
            long sourceOpening,
            long destinationOpening) {
        jdbc.update(
                """
                INSERT INTO transfers (
                    id, source_account_id, destination_account_id, amount_minor, currency, status
                ) VALUES (?, ?, ?, ?, 'USD', 'POSTED')
                """,
                transferId, source, destination, amountMinor);
        jdbc.update("UPDATE accounts SET balance_minor = ? WHERE id = ?", sourceOpening - amountMinor, source);
        jdbc.update(
                "UPDATE accounts SET balance_minor = ? WHERE id = ?",
                destinationOpening + amountMinor,
                destination);
        jdbc.update(
                """
                INSERT INTO ledger_entries (id, transfer_id, account_id, amount_minor, currency, entry_side)
                VALUES (?, ?, ?, ?, 'USD', 'DEBIT')
                """,
                UUID.randomUUID(), transferId, source, -amountMinor);
        jdbc.update(
                """
                INSERT INTO ledger_entries (id, transfer_id, account_id, amount_minor, currency, entry_side)
                VALUES (?, ?, ?, ?, 'USD', 'CREDIT')
                """,
                UUID.randomUUID(), transferId, destination, amountMinor);
        jdbc.update(
                """
                INSERT INTO idempotency_records
                    (source_account_id, idempotency_key, request_hash, transfer_id)
                VALUES (?, ?, ?, ?)
                """,
                source,
                "v1-preexisting-" + transferId,
                requestHash(source, destination, amountMinor),
                transferId);
    }

    private static String requestHash(UUID source, UUID destination, long amountMinor) {
        String canonical = source + "\n" + destination + "\n" + amountMinor + "\nUSD";
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private HttpResult get(String path) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create("http://127.0.0.1:" + port + path))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new HttpResult(response.statusCode(), response.body());
        } catch (IOException exception) {
            throw new AssertionError("HTTP request failed", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("HTTP request was interrupted", exception);
        }
    }

    private ReconciliationResponse readReconciliation(String body) {
        try {
            return objectMapper.readValue(body, ReconciliationResponse.class);
        } catch (RuntimeException exception) {
            throw new AssertionError("Unreadable reconciliation response: " + body, exception);
        }
    }

    private long openingBalance(UUID accountId) {
        return queryLong("SELECT opening_balance_minor FROM accounts WHERE id = ?", accountId);
    }

    private long balance(UUID accountId) {
        return queryLong("SELECT balance_minor FROM accounts WHERE id = ?", accountId);
    }

    private boolean columnExists(String table, String column) {
        return columnExists(jdbc, table, column);
    }

    private boolean tableExists(String table) {
        return tableExists(jdbc, table);
    }

    private static boolean columnExists(JdbcTemplate jdbc, String table, String column) {
        Number value = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = ? AND column_name = ?
                """,
                Number.class,
                table,
                column);
        return value != null && value.longValue() == 1;
    }

    private static boolean tableExists(JdbcTemplate jdbc, String table) {
        Number value = jdbc.queryForObject(
                """
                SELECT COUNT(*)
                FROM information_schema.tables
                WHERE table_schema = 'public' AND table_name = ?
                """,
                Number.class,
                table);
        return value != null && value.longValue() == 1;
    }

    private long queryLong(String sql, Object... args) {
        Number value = jdbc.queryForObject(sql, Number.class, args);
        assertThat(value).isNotNull();
        return value.longValue();
    }

    private record HttpResult(int status, String body) {
    }

    private record OutboxAfterV2(
            UUID id,
            boolean hasNextAttempt,
            Object leaseUntil,
            Object deadLetteredAt,
            String lastError,
            int attemptCount) {
    }
}
