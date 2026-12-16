package com.wjdartmouth.paymentplatform.transfer;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import com.wjdartmouth.paymentplatform.account.AccountResponse;
import com.wjdartmouth.paymentplatform.api.ApiError;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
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
 * Week 2 checks for posting, replay, and the accounting invariants.
 * Each test uses its own synthetic accounts on a disposable PostgreSQL database.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "payment.outbox.poll-interval-ms=3600000",
                "spring.datasource.hikari.maximum-pool-size=40"
        })
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class TransferInvariantTests {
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

    @Test
    @Order(1)
    @DisplayName("Transfer posting updates balances and writes one debit/credit pair")
    void transferPostingUpdatesBalancesAndWritesOneDebitCreditPair() {
        UUID source = insertAccount("USD", 100_000);
        UUID destination = insertAccount("USD", 25_000);
        String key = "posting-" + source;

        HttpResult created = postTransfer(source, destination, 2_500, "USD", key);
        TransferResponse transfer = assertCreated(created, source, destination, 2_500, "USD");

        assertAccountBalance(source, 97_500, "USD");
        assertAccountBalance(destination, 27_500, "USD");
        assertSingleBalancedPosting(transfer.transferId(), source, destination, 2_500, "USD");
        assertThat(transferCount(source, destination)).isEqualTo(1);
        assertThat(idempotencyCount(source, key)).isEqualTo(1);
        assertThat(outboxCount(transfer.transferId())).isEqualTo(1);
        assertThat(storedTransferId(source, key)).isEqualTo(transfer.transferId());

        HttpResult fetched = get("/v1/transfers/" + transfer.transferId());
        assertThat(fetched.status()).as(fetched.body()).isEqualTo(200);
        assertThat(readTransfer(fetched.body())).isEqualTo(transfer);
    }

    @Test
    @Order(2)
    @DisplayName("Same-key replay returns the original transfer and does not post again")
    void sameKeyReplayReturnsTheOriginalTransferWithoutPostingAgain() {
        UUID source = insertAccount("USD", 8_000);
        UUID destination = insertAccount("USD", 1_500);
        String key = "replay-" + source;

        HttpResult created = postTransfer(source, destination, 400, "USD", key);
        TransferResponse original = assertCreated(created, source, destination, 400, "USD");

        for (int attempt = 0; attempt < 3; attempt++) {
            HttpResult replay = postTransfer(source, destination, 400, "USD", key);
            assertReplay(original, replay);
        }

        assertAccountBalance(source, 7_600, "USD");
        assertAccountBalance(destination, 1_900, "USD");
        assertSingleBalancedPosting(original.transferId(), source, destination, 400, "USD");
        assertThat(transferCount(source, destination)).isEqualTo(1);
        assertThat(ledgerCount(source, destination)).isEqualTo(2);
        assertThat(idempotencyCount(source, key)).isEqualTo(1);
        assertThat(outboxCount(original.transferId())).isEqualTo(1);
        assertThat(ledgerSum(source, destination)).isZero();
    }

    @Test
    @Order(3)
    @DisplayName("Reusing a key with a different body conflicts and does not post")
    void reusedKeyWithDifferentBodyConflictsAndDoesNotPost() {
        UUID source = insertAccount("USD", 10_000);
        UUID destination = insertAccount("USD", 500);
        String key = "mismatch-" + source;

        HttpResult created = postTransfer(source, destination, 2_500, "USD", key);
        TransferResponse original = assertCreated(created, source, destination, 2_500, "USD");

        HttpResult mismatch = postTransfer(source, destination, 2_600, "USD", key);
        assertThat(mismatch.status()).as(mismatch.body()).isEqualTo(409);
        assertThat(readError(mismatch.body()).code()).isEqualTo("IDEMPOTENCY_KEY_REUSED");

        assertAccountBalance(source, 7_500, "USD");
        assertAccountBalance(destination, 3_000, "USD");
        assertThat(transferCount(source, destination)).isEqualTo(1);
        assertThat(idempotencyCount(source, key)).isEqualTo(1);
        assertThat(storedTransferId(source, key)).isEqualTo(original.transferId());
        assertSingleBalancedPosting(original.transferId(), source, destination, 2_500, "USD");

        HttpResult replay = postTransfer(source, destination, 2_500, "USD", key);
        assertReplay(original, replay);
        assertAccountBalance(source, 7_500, "USD");
        assertAccountBalance(destination, 3_000, "USD");
    }

    @Test
    @Order(4)
    @DisplayName("Insufficient funds does not overdraw, post, or consume the key")
    void insufficientFundsDoesNotPostOverdrawOrConsumeTheKey() {
        UUID source = insertAccount("USD", 1_000);
        UUID destination = insertAccount("USD", 0);
        String key = "funds-" + source;

        HttpResult rejected = postTransfer(source, destination, 1_001, "USD", key);
        assertThat(rejected.status()).as(rejected.body()).isEqualTo(422);
        assertThat(readError(rejected.body()).code()).isEqualTo("INSUFFICIENT_FUNDS");
        assertNoActivity(source, 1_000, destination, 0, key);

        HttpResult created = postTransfer(source, destination, 1_000, "USD", key);
        TransferResponse transfer = assertCreated(created, source, destination, 1_000, "USD");
        assertAccountBalance(source, 0, "USD");
        assertAccountBalance(destination, 1_000, "USD");
        assertSingleBalancedPosting(transfer.transferId(), source, destination, 1_000, "USD");
        assertThat(balance(source)).isZero();
        assertThat(transferCount(source, destination)).isEqualTo(1);

        HttpResult replay = postTransfer(source, destination, 1_000, "USD", key);
        assertReplay(transfer, replay);
        assertAccountBalance(source, 0, "USD");
        assertAccountBalance(destination, 1_000, "USD");
        assertThat(ledgerCount(source, destination)).isEqualTo(2);
    }

    @Test
    @Order(5)
    @DisplayName("Currency mismatch does not post or consume the key")
    void currencyMismatchDoesNotPostOrConsumeTheKey() {
        UUID source = insertAccount("USD", 5_000);
        UUID destination = insertAccount("USD", 1_000);
        String requestKey = "currency-request-" + source;

        HttpResult requestMismatch = postTransfer(source, destination, 100, "EUR", requestKey);
        assertThat(requestMismatch.status()).as(requestMismatch.body()).isEqualTo(422);
        assertThat(readError(requestMismatch.body()).code()).isEqualTo("TRANSFER_NOT_ALLOWED");
        assertNoActivity(source, 5_000, destination, 1_000, requestKey);

        HttpResult corrected = postTransfer(source, destination, 100, "USD", requestKey);
        TransferResponse transfer = assertCreated(corrected, source, destination, 100, "USD");
        assertAccountBalance(source, 4_900, "USD");
        assertAccountBalance(destination, 1_100, "USD");
        assertSingleBalancedPosting(transfer.transferId(), source, destination, 100, "USD");

        UUID crossSource = insertAccount("USD", 5_000);
        UUID eurDestination = insertAccount("EUR", 9_000);
        String accountKey = "currency-accounts-" + crossSource;

        HttpResult accountMismatch = postTransfer(crossSource, eurDestination, 50, "USD", accountKey);
        assertThat(accountMismatch.status()).as(accountMismatch.body()).isEqualTo(422);
        assertThat(readError(accountMismatch.body()).code()).isEqualTo("TRANSFER_NOT_ALLOWED");
        assertNoActivity(crossSource, 5_000, eurDestination, 9_000, accountKey);
        assertThat(currency(eurDestination)).isEqualTo("EUR");
    }

    @Test
    @Order(6)
    @DisplayName("Competing transfers cannot overdraw the source")
    @Timeout(90)
    void competingTransfersCannotOverdrawTheSource() {
        UUID source = insertAccount("USD", 1_000);
        UUID destination = insertAccount("USD", 0);
        int attempts = 20;
        long amount = 100;

        List<HttpResult> results = race(attempts, index -> postTransfer(
                source, destination, amount, "USD", "compete-" + source + "-" + index));

        List<HttpResult> created = results.stream().filter(result -> result.status() == 201).toList();
        List<HttpResult> rejected = results.stream().filter(result -> result.status() == 422).toList();
        assertThat(created).as(describe(results)).hasSize(10);
        assertThat(rejected).hasSize(10);
        assertThat(rejected).allSatisfy(result ->
                assertThat(readError(result.body()).code()).isEqualTo("INSUFFICIENT_FUNDS"));

        Set<UUID> transferIds = new HashSet<>();
        for (HttpResult result : created) {
            TransferResponse transfer = readTransfer(result.body());
            assertThat(result.idempotencyReplayed()).isNull();
            assertThat(transfer.amountMinor()).isEqualTo(amount);
            transferIds.add(transfer.transferId());
            assertSingleBalancedPosting(transfer.transferId(), source, destination, amount, "USD");
        }
        assertThat(transferIds).hasSize(10);
        assertAccountBalance(source, 0, "USD");
        assertAccountBalance(destination, 1_000, "USD");
        assertThat(transferCount(source, destination)).isEqualTo(10);
        assertThat(ledgerCount(source, destination)).isEqualTo(20);
        assertThat(ledgerSum(source, destination)).isZero();
        assertThat(balance(source) + balance(destination)).isEqualTo(1_000);
    }

    @Test
    @Order(7)
    @DisplayName("Concurrent requests with the same key post one transfer and replay")
    @Timeout(90)
    void concurrentSameKeyRequestsPostOneTransferAndReplay() {
        UUID source = insertAccount("USD", 5_000);
        UUID destination = insertAccount("USD", 0);
        String key = "concurrent-replay-" + source;

        List<HttpResult> results = race(12, index ->
                postTransfer(source, destination, 100, "USD", key));

        assertThat(results).as(describe(results)).allSatisfy(result ->
                assertThat(result.status()).isIn(200, 201));
        assertThat(results.stream().filter(result -> result.status() == 201)).hasSize(1);
        assertThat(results.stream().filter(result -> result.status() == 200)).allSatisfy(result ->
                assertThat(result.idempotencyReplayed()).isEqualTo("true"));

        Set<UUID> transferIds = new HashSet<>();
        TransferResponse posted = null;
        for (HttpResult result : results) {
            TransferResponse transfer = readTransfer(result.body());
            transferIds.add(transfer.transferId());
            if (result.status() == 201) {
                posted = transfer;
            }
        }
        assertThat(transferIds).hasSize(1);
        assertThat(posted).isNotNull();
        for (HttpResult result : results) {
            if (result.status() == 200) {
                assertThat(readTransfer(result.body())).isEqualTo(posted);
            }
        }
        assertSingleBalancedPosting(posted.transferId(), source, destination, 100, "USD");
        assertAccountBalance(source, 4_900, "USD");
        assertAccountBalance(destination, 100, "USD");
        assertThat(transferCount(source, destination)).isEqualTo(1);
        assertThat(idempotencyCount(source, key)).isEqualTo(1);
        assertThat(outboxCount(posted.transferId())).isEqualTo(1);
        assertThat(ledgerSum(source, destination)).isZero();
    }

    @Test
    @Order(8)
    @DisplayName("Opposite-direction transfers compete without breaking conservation")
    @Timeout(90)
    void oppositeDirectionTransfersConserveBalances() {
        UUID source = insertAccount("USD", 5_000);
        UUID destination = insertAccount("USD", 5_000);
        long amount = 250;
        int eachWay = 8;

        List<HttpResult> results = race(eachWay * 2, index -> {
            if (index < eachWay) {
                return postTransfer(source, destination, amount, "USD", "forward-" + source + "-" + index);
            }
            return postTransfer(destination, source, amount, "USD", "reverse-" + destination + "-" + index);
        });

        assertThat(results).as(describe(results)).allSatisfy(result ->
                assertThat(result.status()).isEqualTo(201));
        Set<UUID> transferIds = new HashSet<>();
        for (HttpResult result : results) {
            TransferResponse transfer = readTransfer(result.body());
            transferIds.add(transfer.transferId());
            if (transfer.sourceAccountId().equals(source)) {
                assertSingleBalancedPosting(transfer.transferId(), source, destination, amount, "USD");
            } else {
                assertSingleBalancedPosting(transfer.transferId(), destination, source, amount, "USD");
            }
        }
        assertThat(transferIds).hasSize(eachWay * 2);
        assertAccountBalance(source, 5_000, "USD");
        assertAccountBalance(destination, 5_000, "USD");
        assertThat(balance(source) + balance(destination)).isEqualTo(10_000);
        assertThat(ledgerCount(source, destination)).isEqualTo(eachWay * 4L);
        assertThat(ledgerSum(source, destination)).isZero();
    }

    @Test
    @Order(9)
    @DisplayName("An idempotency key is scoped to the source account")
    void sameIdempotencyKeyIsScopedToTheSourceAccount() {
        UUID sourceA = insertAccount("USD", 1_000);
        UUID sourceB = insertAccount("USD", 1_000);
        UUID destination = insertAccount("USD", 0);
        String key = "shared-demo-key";

        HttpResult first = postTransfer(sourceA, destination, 100, "USD", key);
        HttpResult second = postTransfer(sourceB, destination, 100, "USD", key);
        TransferResponse transferA = assertCreated(first, sourceA, destination, 100, "USD");
        TransferResponse transferB = assertCreated(second, sourceB, destination, 100, "USD");

        assertThat(transferA.transferId()).isNotEqualTo(transferB.transferId());
        assertAccountBalance(sourceA, 900, "USD");
        assertAccountBalance(sourceB, 900, "USD");
        assertAccountBalance(destination, 200, "USD");
        assertSingleBalancedPosting(transferA.transferId(), sourceA, destination, 100, "USD");
        assertSingleBalancedPosting(transferB.transferId(), sourceB, destination, 100, "USD");
        assertThat(idempotencyCount(sourceA, key)).isEqualTo(1);
        assertThat(idempotencyCount(sourceB, key)).isEqualTo(1);
        assertThat(storedTransferId(sourceA, key)).isEqualTo(transferA.transferId());
        assertThat(storedTransferId(sourceB, key)).isEqualTo(transferB.transferId());
        assertThat(queryLong(
                """
                SELECT COALESCE(SUM(amount_minor), 0)
                FROM ledger_entries
                WHERE account_id IN (?, ?, ?)
                """,
                sourceA, sourceB, destination)).isZero();
    }

    private UUID insertAccount(String currency, long balanceMinor) {
        UUID accountId = UUID.randomUUID();
        jdbc.update(
                """
                INSERT INTO accounts (id, currency, balance_minor, opening_balance_minor)
                VALUES (?, ?, ?, ?)
                """,
                accountId, currency, balanceMinor, balanceMinor);
        return accountId;
    }

    private List<HttpResult> race(int threads, IntFunction<HttpResult> request) {
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CyclicBarrier barrier = new CyclicBarrier(threads);
        try {
            List<Future<HttpResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                int index = i;
                futures.add(executor.submit(() -> {
                    barrier.await(20, TimeUnit.SECONDS);
                    return request.apply(index);
                }));
            }
            List<HttpResult> results = new ArrayList<>();
            for (Future<HttpResult> future : futures) {
                results.add(future.get(30, TimeUnit.SECONDS));
            }
            return results;
        } catch (Exception exception) {
            throw new AssertionError("Competing transfers did not finish", exception);
        } finally {
            executor.shutdownNow();
        }
    }

    private HttpResult postTransfer(
            UUID source, UUID destination, long amountMinor, String currency, String key) {
        String json = """
                {"sourceAccountId":"%s","destinationAccountId":"%s","amountMinor":%d,"currency":"%s"}
                """.formatted(source, destination, amountMinor, currency);
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl() + "/v1/transfers"))
                .timeout(Duration.ofSeconds(20))
                .header("Content-Type", "application/json")
                .header("Idempotency-Key", key)
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        return send(request);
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
                    response.headers().firstValue("Idempotency-Replayed").orElse(null),
                    response.headers().firstValue("Location").orElse(null),
                    response.body());
        } catch (IOException exception) {
            throw new AssertionError("HTTP request failed", exception);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError("HTTP request was interrupted", exception);
        }
    }

    private TransferResponse assertCreated(
            HttpResult result,
            UUID source,
            UUID destination,
            long amountMinor,
            String currency) {
        assertThat(result.status()).as(result.body()).isEqualTo(201);
        assertThat(result.idempotencyReplayed()).isNull();
        TransferResponse transfer = readTransfer(result.body());
        assertThat(transfer.status()).isEqualTo("POSTED");
        assertThat(transfer.sourceAccountId()).isEqualTo(source);
        assertThat(transfer.destinationAccountId()).isEqualTo(destination);
        assertThat(transfer.amountMinor()).isEqualTo(amountMinor);
        assertThat(transfer.currency()).isEqualTo(currency);
        assertThat(transfer.transferId()).isNotNull();
        assertThat(transfer.createdAt()).isNotNull();
        assertThat(result.location()).endsWith("/v1/transfers/" + transfer.transferId());
        return transfer;
    }

    private void assertReplay(TransferResponse original, HttpResult result) {
        assertThat(result.status()).as(result.body()).isEqualTo(200);
        assertThat(result.idempotencyReplayed()).isEqualTo("true");
        assertThat(result.location()).endsWith("/v1/transfers/" + original.transferId());
        assertThat(readTransfer(result.body())).isEqualTo(original);
    }

    private void assertSingleBalancedPosting(
            UUID transferId,
            UUID source,
            UUID destination,
            long amountMinor,
            String currency) {
        List<LedgerRow> rows = jdbc.query(
                """
                SELECT account_id, amount_minor, currency, entry_side
                FROM ledger_entries
                WHERE transfer_id = ?
                """,
                (rs, rowNum) -> new LedgerRow(
                        rs.getObject("account_id", UUID.class),
                        rs.getLong("amount_minor"),
                        rs.getString("currency"),
                        rs.getString("entry_side")),
                transferId);
        assertThat(rows).hasSize(2);
        LedgerRow debit = rows.stream()
                .filter(row -> "DEBIT".equals(row.entrySide()))
                .findFirst()
                .orElseThrow();
        LedgerRow credit = rows.stream()
                .filter(row -> "CREDIT".equals(row.entrySide()))
                .findFirst()
                .orElseThrow();
        assertThat(debit.accountId()).isEqualTo(source);
        assertThat(debit.amountMinor()).isEqualTo(-amountMinor);
        assertThat(debit.currency()).isEqualTo(currency);
        assertThat(credit.accountId()).isEqualTo(destination);
        assertThat(credit.amountMinor()).isEqualTo(amountMinor);
        assertThat(credit.currency()).isEqualTo(currency);
        assertThat(debit.amountMinor() + credit.amountMinor()).isZero();
    }

    private void assertNoActivity(
            UUID source, long sourceBalance, UUID destination, long destinationBalance, String key) {
        assertAccountBalance(source, sourceBalance, currency(source));
        assertAccountBalance(destination, destinationBalance, currency(destination));
        assertThat(transferCount(source, destination)).isZero();
        assertThat(ledgerCount(source, destination)).isZero();
        assertThat(idempotencyCount(source, key)).isZero();
    }

    private void assertAccountBalance(UUID accountId, long expected, String currency) {
        assertThat(balance(accountId)).isEqualTo(expected).isGreaterThanOrEqualTo(0);
        AccountResponse account = getAccount(accountId);
        assertThat(account.accountId()).isEqualTo(accountId);
        assertThat(account.currency()).isEqualTo(currency);
        assertThat(account.balanceMinor()).isEqualTo(expected);
        assertProjectionMatchesLedger(accountId);
    }

    private void assertProjectionMatchesLedger(UUID accountId) {
        long drift = queryLong(
                """
                SELECT account.balance_minor - account.opening_balance_minor - COALESCE((
                    SELECT SUM(entry.amount_minor)
                    FROM ledger_entries AS entry
                    WHERE entry.account_id = account.id
                ), 0)
                FROM accounts AS account
                WHERE account.id = ?
                """,
                accountId);
        assertThat(drift).isZero();
    }

    private AccountResponse getAccount(UUID accountId) {
        HttpResult result = get("/v1/accounts/" + accountId);
        assertThat(result.status()).as(result.body()).isEqualTo(200);
        try {
            return objectMapper.readValue(result.body(), AccountResponse.class);
        } catch (RuntimeException exception) {
            throw new AssertionError("Unreadable account response: " + result.body(), exception);
        }
    }

    private TransferResponse readTransfer(String body) {
        try {
            return objectMapper.readValue(body, TransferResponse.class);
        } catch (RuntimeException exception) {
            throw new AssertionError("Unreadable transfer response: " + body, exception);
        }
    }

    private ApiError readError(String body) {
        try {
            return objectMapper.readValue(body, ApiError.class);
        } catch (RuntimeException exception) {
            throw new AssertionError("Unreadable error response: " + body, exception);
        }
    }

    private long balance(UUID accountId) {
        return queryLong("SELECT balance_minor FROM accounts WHERE id = ?", accountId);
    }

    private String currency(UUID accountId) {
        return jdbc.queryForObject("SELECT currency FROM accounts WHERE id = ?", String.class, accountId);
    }

    private long transferCount(UUID first, UUID second) {
        return queryLong(
                """
                SELECT COUNT(*) FROM transfers
                WHERE source_account_id IN (?, ?) OR destination_account_id IN (?, ?)
                """,
                first, second, first, second);
    }

    private long ledgerCount(UUID first, UUID second) {
        return queryLong(
                "SELECT COUNT(*) FROM ledger_entries WHERE account_id IN (?, ?)",
                first, second);
    }

    private long ledgerSum(UUID first, UUID second) {
        return queryLong(
                """
                SELECT COALESCE(SUM(amount_minor), 0)
                FROM ledger_entries
                WHERE account_id IN (?, ?)
                """,
                first, second);
    }

    private long idempotencyCount(UUID source, String key) {
        return queryLong(
                """
                SELECT COUNT(*) FROM idempotency_records
                WHERE source_account_id = ? AND idempotency_key = ?
                """,
                source, key);
    }

    private UUID storedTransferId(UUID source, String key) {
        return jdbc.queryForObject(
                """
                SELECT transfer_id FROM idempotency_records
                WHERE source_account_id = ? AND idempotency_key = ?
                """,
                UUID.class,
                source,
                key);
    }

    private long outboxCount(UUID transferId) {
        return queryLong(
                """
                SELECT COUNT(*) FROM outbox_events
                WHERE aggregate_id = ? AND event_type = 'TransferPosted'
                """,
                transferId);
    }

    private long queryLong(String sql, Object... args) {
        Number value = jdbc.queryForObject(sql, Number.class, args);
        assertThat(value).isNotNull();
        return value.longValue();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + port;
    }

    private static String describe(List<HttpResult> results) {
        StringBuilder description = new StringBuilder();
        for (HttpResult result : results) {
            description.append(result.status()).append(' ').append(result.body()).append('\n');
        }
        return description.toString();
    }

    private record HttpResult(int status, String idempotencyReplayed, String location, String body) {
    }

    private record LedgerRow(UUID accountId, long amountMinor, String currency, String entrySide) {
    }
}
