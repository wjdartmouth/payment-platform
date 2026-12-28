package com.wjdartmouth.paymentplatform.operations;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import com.wjdartmouth.paymentplatform.outbox.OutboxPublisher;
import com.wjdartmouth.paymentplatform.transfer.TransferResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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
 * Week 4 checks for reconciliation on clean and transferred data, detection of
 * deliberately introduced discrepancies, and Prometheus scrape output.
 * Each discrepancy is restored so later checks still see a balanced ledger.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "payment.outbox.poll-interval-ms=3600000"
        })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ReconciliationAndMetricsTests {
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

    @Test
    @Order(1)
    @DisplayName("Clean seeded data reconciles as balanced with no transfers")
    void cleanSeededDataReconcilesAsBalanced() {
        assertThat(transferCount()).isZero();
        assertThat(accountCount()).isEqualTo(2);

        HttpResult result = get("/v1/operations/reconciliation");
        assertThat(result.status()).as(result.body()).isEqualTo(200);
        ReconciliationResponse report = readReconciliation(result.body());
        assertThat(report.balanced()).isTrue();
        assertThat(report.accountCount()).isEqualTo(2);
        assertThat(report.accountBalanceMismatches()).isZero();
        assertThat(report.transferCount()).isZero();
        assertThat(report.transferInvariantViolations()).isZero();
        assertThat(report.checkedAt()).isNotNull();
        assertThat(result.body()).contains("\"balanced\":true");
        assertThat(result.body()).contains("\"accountBalanceMismatches\":0");
        assertThat(result.body()).contains("\"transferInvariantViolations\":0");
        assertThat(result.body()).contains("\"transferCount\":0");
    }

    @Test
    @Order(2)
    @DisplayName("Valid transfers keep reconciliation balanced and report the transfer count")
    void validTransfersKeepReconciliationBalanced() {
        UUID source = insertAccount(10_000);
        UUID destination = insertAccount(2_000);
        TransferResponse first = postTransfer(source, destination, 1_500, "recon-valid-" + source);
        TransferResponse second = postTransfer(source, destination, 500, "recon-valid-2-" + source);

        assertThat(first.transferId()).isNotEqualTo(second.transferId());
        assertThat(balance(source)).isEqualTo(8_000);
        assertThat(balance(destination)).isEqualTo(4_000);

        HttpResult result = get("/v1/operations/reconciliation");
        assertThat(result.status()).as(result.body()).isEqualTo(200);
        ReconciliationResponse report = readReconciliation(result.body());
        assertThat(report.balanced()).isTrue();
        assertThat(report.accountBalanceMismatches()).isZero();
        assertThat(report.transferInvariantViolations()).isZero();
        assertThat(report.transferCount()).isEqualTo(2);
        assertThat(report.accountCount()).isEqualTo(4);
        assertThat(transferCount()).isEqualTo(2);
    }

    @Test
    @Order(3)
    @DisplayName("A direct account balance edit is reported as an account mismatch")
    void accountBalanceProjectionMismatchIsReported() {
        UUID source = insertAccount(6_000);
        UUID destination = insertAccount(1_000);
        postTransfer(source, destination, 250, "recon-balance-" + source);

        long original = balance(source);
        jdbc.update("UPDATE accounts SET balance_minor = ? WHERE id = ?", original + 75, source);
        try {
            HttpResult result = get("/v1/operations/reconciliation");
            assertThat(result.status()).as(result.body()).isEqualTo(200);
            ReconciliationResponse report = readReconciliation(result.body());
            assertThat(report.balanced()).isFalse();
            assertThat(report.accountBalanceMismatches()).isPositive();
            assertThat(report.transferCount()).isPositive();
        } finally {
            jdbc.update("UPDATE accounts SET balance_minor = ? WHERE id = ?", original, source);
        }

        ReconciliationResponse restored = readReconciliation(get("/v1/operations/reconciliation").body());
        assertThat(restored.balanced()).isTrue();
        assertThat(restored.accountBalanceMismatches()).isZero();
        assertThat(restored.transferInvariantViolations()).isZero();
    }

    @Test
    @Order(4)
    @DisplayName("A missing ledger posting is reported as a transfer invariant violation")
    void transferPostingInvariantViolationIsReported() {
        UUID source = insertAccount(7_000);
        UUID destination = insertAccount(500);
        TransferResponse transfer = postTransfer(source, destination, 300, "recon-ledger-" + source);
        LedgerRow credit = creditEntry(transfer.transferId());

        jdbc.update("DELETE FROM ledger_entries WHERE id = ?", credit.id());
        try {
            HttpResult result = get("/v1/operations/reconciliation");
            assertThat(result.status()).as(result.body()).isEqualTo(200);
            ReconciliationResponse report = readReconciliation(result.body());
            assertThat(report.balanced()).isFalse();
            assertThat(report.transferInvariantViolations()).isPositive();
        } finally {
            jdbc.update(
                    """
                    INSERT INTO ledger_entries
                        (id, transfer_id, account_id, amount_minor, currency, entry_side)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """,
                    credit.id(),
                    credit.transferId(),
                    credit.accountId(),
                    credit.amountMinor(),
                    credit.currency(),
                    credit.entrySide());
        }

        ReconciliationResponse restored = readReconciliation(get("/v1/operations/reconciliation").body());
        assertThat(restored.balanced()).isTrue();
        assertThat(restored.accountBalanceMismatches()).isZero();
        assertThat(restored.transferInvariantViolations()).isZero();
    }

    @Test
    @Order(5)
    @DisplayName("Prometheus endpoint is scrapeable and records balanced and imbalanced checks")
    void prometheusEndpointIsScrapeableAndRecordsReconciliationResults() {
        UUID source = insertAccount(4_000);
        UUID destination = insertAccount(1_000);
        postTransfer(source, destination, 200, "recon-metrics-" + source);
        publisher.publishDueEvents();

        HttpResult balanced = get("/v1/operations/reconciliation");
        assertThat(balanced.status()).as(balanced.body()).isEqualTo(200);
        assertThat(readReconciliation(balanced.body()).balanced()).isTrue();

        long original = balance(source);
        jdbc.update("UPDATE accounts SET balance_minor = ? WHERE id = ?", original + 10, source);
        try {
            HttpResult imbalanced = get("/v1/operations/reconciliation");
            assertThat(imbalanced.status()).as(imbalanced.body()).isEqualTo(200);
            assertThat(readReconciliation(imbalanced.body()).balanced()).isFalse();
        } finally {
            jdbc.update("UPDATE accounts SET balance_minor = ? WHERE id = ?", original, source);
        }

        HttpResult scrape = get("/actuator/prometheus");
        assertThat(scrape.status()).as(scrape.body()).isEqualTo(200);
        assertThat(scrape.contentType()).containsIgnoringCase("text/plain");
        assertThat(scrape.body()).contains("# HELP");
        assertThat(scrape.body()).contains("# TYPE");
        assertThat(scrape.body()).contains("payment_reconciliation_checks_total");
        assertThat(metricValue(scrape.body(), "payment_reconciliation_checks_total", "result=\"balanced\""))
                .isGreaterThanOrEqualTo(1.0);
        assertThat(metricValue(scrape.body(), "payment_reconciliation_checks_total", "result=\"imbalanced\""))
                .isGreaterThanOrEqualTo(1.0);
        assertThat(scrape.body()).contains("http_server_requests");
        assertThat(scrape.body()).contains("jvm_memory_used_bytes");
        assertThat(scrape.body()).contains("payment_outbox_published_total");
        assertThat(scrape.body()).contains("jdbc_connections");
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

    private TransferResponse postTransfer(UUID source, UUID destination, long amountMinor, String key) {
        String json = """
                {"sourceAccountId":"%s","destinationAccountId":"%s","amountMinor":%d,"currency":"USD"}
                """.formatted(source, destination, amountMinor);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + "/v1/transfers"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResult result = send(request);
        assertThat(result.status()).as(result.body()).isEqualTo(201);
        try {
            return objectMapper.readValue(result.body(), TransferResponse.class);
        } catch (RuntimeException exception) {
            throw new AssertionError("Unreadable transfer response: " + result.body(), exception);
        }
    }

    private HttpResult get(String path) {
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + path))
                .timeout(Duration.ofSeconds(20))
                .GET()
                .build();
        return send(request);
    }

    private HttpResult send(HttpRequest request) {
        try {
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new HttpResult(
                    response.statusCode(),
                    response.headers().firstValue("Content-Type").orElse(""),
                    response.body());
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

    private LedgerRow creditEntry(UUID transferId) {
        List<LedgerRow> rows = jdbc.query(
                """
                SELECT id, transfer_id, account_id, amount_minor, currency, entry_side
                FROM ledger_entries
                WHERE transfer_id = ? AND entry_side = 'CREDIT'
                """,
                (rs, rowNum) -> new LedgerRow(
                        rs.getObject("id", UUID.class),
                        rs.getObject("transfer_id", UUID.class),
                        rs.getObject("account_id", UUID.class),
                        rs.getLong("amount_minor"),
                        rs.getString("currency"),
                        rs.getString("entry_side")),
                transferId);
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private double metricValue(String scrape, String metric, String label) {
        for (String line : scrape.split("\n")) {
            if (line.startsWith(metric) && line.contains(label) && !line.startsWith("#")) {
                String[] parts = line.trim().split("\\s+");
                return Double.parseDouble(parts[parts.length - 1]);
            }
        }
        throw new AssertionError("Missing metric " + metric + " with " + label + " in scrape:\n" + scrape);
    }

    private long balance(UUID accountId) {
        return queryLong("SELECT balance_minor FROM accounts WHERE id = ?", accountId);
    }

    private long accountCount() {
        return queryLong("SELECT COUNT(*) FROM accounts");
    }

    private long transferCount() {
        return queryLong("SELECT COUNT(*) FROM transfers");
    }

    private long queryLong(String sql, Object... args) {
        Number value = jdbc.queryForObject(sql, Number.class, args);
        assertThat(value).isNotNull();
        return value.longValue();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private record HttpResult(int status, String contentType, String body) {
    }

    private record LedgerRow(
            UUID id,
            UUID transferId,
            UUID accountId,
            long amountMinor,
            String currency,
            String entrySide) {
    }
}
