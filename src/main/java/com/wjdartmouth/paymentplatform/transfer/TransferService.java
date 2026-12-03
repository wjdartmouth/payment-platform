package com.wjdartmouth.paymentplatform.transfer;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.wjdartmouth.paymentplatform.api.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class TransferService {
    private static final Pattern IDEMPOTENCY_KEY = Pattern.compile("^[\\x20-\\x7E]{1,128}$");

    private final JdbcTemplate jdbc;

    public TransferService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public TransferResult createTransfer(TransferRequest request, String idempotencyKey) {
        validateRequest(request, idempotencyKey);
        String requestHash = requestHash(request);

        Optional<IdempotencyRecord> existing = findIdempotency(request.sourceAccountId(), idempotencyKey);
        if (existing.isPresent()) {
            return replayOrReject(existing.get(), requestHash);
        }

        // The database sorts UUIDs before taking row locks, so opposite-direction
        // transfers acquire account locks in the same order and reduce deadlocks.
        List<AccountRow> lockedAccounts = jdbc.query(
                """
                SELECT id, currency, balance_minor
                FROM accounts
                WHERE id IN (?, ?)
                ORDER BY id
                FOR UPDATE
                """,
                (rs, rowNum) -> new AccountRow(
                        rs.getObject("id", UUID.class),
                        rs.getString("currency"),
                        rs.getLong("balance_minor")),
                request.sourceAccountId(),
                request.destinationAccountId());

        if (lockedAccounts.size() != 2) {
            throw new ApiException(HttpStatus.NOT_FOUND, "ACCOUNT_NOT_FOUND",
                    "One or both accounts do not exist.");
        }

        // A concurrent request with the same key may have committed while this
        // request waited for the source account lock.
        existing = findIdempotency(request.sourceAccountId(), idempotencyKey);
        if (existing.isPresent()) {
            return replayOrReject(existing.get(), requestHash);
        }

        Map<UUID, AccountRow> byId = lockedAccounts.stream()
                .collect(Collectors.toMap(AccountRow::id, row -> row));
        AccountRow source = byId.get(request.sourceAccountId());
        AccountRow destination = byId.get(request.destinationAccountId());

        if (!source.currency().equals(destination.currency())
                || !source.currency().equals(request.currency())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "TRANSFER_NOT_ALLOWED",
                    "The transfer accounts and request must use the same currency.");
        }

        if (source.balanceMinor() < request.amountMinor()) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "INSUFFICIENT_FUNDS",
                    "The source account does not have sufficient funds.");
        }

        final long newDestinationBalance;
        try {
            newDestinationBalance = Math.addExact(destination.balanceMinor(), request.amountMinor());
        } catch (ArithmeticException exception) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "TRANSFER_LIMIT_EXCEEDED",
                    "The destination balance would exceed the supported range.");
        }

        UUID transferId = UUID.randomUUID();
        UUID debitEntryId = UUID.randomUUID();
        UUID creditEntryId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        OffsetDateTime createdAt = jdbc.queryForObject(
                """
                INSERT INTO transfers (
                    id, source_account_id, destination_account_id,
                    amount_minor, currency, status
                ) VALUES (?, ?, ?, ?, ?, 'POSTED')
                RETURNING created_at
                """,
                (rs, rowNum) -> rs.getObject("created_at", OffsetDateTime.class),
                transferId,
                request.sourceAccountId(),
                request.destinationAccountId(),
                request.amountMinor(),
                request.currency());

        jdbc.update("UPDATE accounts SET balance_minor = ? WHERE id = ?",
                source.balanceMinor() - request.amountMinor(), source.id());
        jdbc.update("UPDATE accounts SET balance_minor = ? WHERE id = ?",
                newDestinationBalance, destination.id());

        insertLedgerEntry(debitEntryId, transferId, source.id(),
                -request.amountMinor(), request.currency(), "DEBIT");
        insertLedgerEntry(creditEntryId, transferId, destination.id(),
                request.amountMinor(), request.currency(), "CREDIT");

        jdbc.update(
                """
                INSERT INTO idempotency_records
                    (source_account_id, idempotency_key, request_hash, transfer_id)
                VALUES (?, ?, ?, ?)
                """,
                request.sourceAccountId(),
                idempotencyKey,
                requestHash,
                transferId);

        String payload = "{\"schemaVersion\":1,\"eventId\":\"" + eventId
                + "\",\"eventType\":\"TransferPosted\",\"transferId\":\"" + transferId
                + "\",\"sourceAccountId\":\"" + source.id()
                + "\",\"destinationAccountId\":\"" + destination.id()
                + "\",\"amountMinor\":" + request.amountMinor()
                + ",\"currency\":\"" + request.currency() + "\"}";
        jdbc.update(
                """
                INSERT INTO outbox_events (id, aggregate_id, event_type, payload)
                VALUES (?, ?, 'TransferPosted', CAST(? AS jsonb))
                """,
                eventId,
                transferId,
                payload);

        return new TransferResult(new TransferResponse(
                transferId,
                "POSTED",
                source.id(),
                destination.id(),
                request.amountMinor(),
                request.currency(),
                createdAt), false);
    }

    @Transactional(readOnly = true)
    public TransferResponse getTransfer(UUID transferId) {
        List<TransferResponse> transfers = jdbc.query(
                """
                SELECT id, status, source_account_id, destination_account_id,
                       amount_minor, currency, created_at
                FROM transfers
                WHERE id = ?
                """,
                (rs, rowNum) -> mapTransfer(rs),
                transferId);

        if (transfers.isEmpty()) {
            throw new ApiException(HttpStatus.NOT_FOUND, "TRANSFER_NOT_FOUND",
                    "The requested transfer does not exist.");
        }
        return transfers.getFirst();
    }

    private TransferResponse mapTransfer(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new TransferResponse(
                rs.getObject("id", UUID.class),
                rs.getString("status"),
                rs.getObject("source_account_id", UUID.class),
                rs.getObject("destination_account_id", UUID.class),
                rs.getLong("amount_minor"),
                rs.getString("currency"),
                rs.getObject("created_at", OffsetDateTime.class));
    }

    private void insertLedgerEntry(
            UUID entryId,
            UUID transferId,
            UUID accountId,
            long amountMinor,
            String currency,
            String side) {
        jdbc.update(
                """
                INSERT INTO ledger_entries
                    (id, transfer_id, account_id, amount_minor, currency, entry_side)
                VALUES (?, ?, ?, ?, ?, ?)
                """,
                entryId, transferId, accountId, amountMinor, currency, side);
    }

    private Optional<IdempotencyRecord> findIdempotency(UUID sourceAccountId, String key) {
        List<IdempotencyRecord> records = jdbc.query(
                """
                SELECT request_hash, transfer_id
                FROM idempotency_records
                WHERE source_account_id = ? AND idempotency_key = ?
                """,
                (rs, rowNum) -> new IdempotencyRecord(
                        rs.getString("request_hash").trim(),
                        rs.getObject("transfer_id", UUID.class)),
                sourceAccountId,
                key);
        return records.stream().findFirst();
    }

    private TransferResult replayOrReject(IdempotencyRecord existing, String requestHash) {
        if (!MessageDigest.isEqual(
                existing.requestHash().getBytes(StandardCharsets.US_ASCII),
                requestHash.getBytes(StandardCharsets.US_ASCII))) {
            throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                    "The idempotency key was already used with a different request.");
        }
        return new TransferResult(getTransfer(existing.transferId()), true);
    }

    private void validateRequest(TransferRequest request, String key) {
        if (request.sourceAccountId().equals(request.destinationAccountId())) {
            throw new ApiException(HttpStatus.UNPROCESSABLE_ENTITY, "TRANSFER_NOT_ALLOWED",
                    "The source and destination accounts must be different.");
        }
        if (key == null || !IDEMPOTENCY_KEY.matcher(key).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Idempotency-Key must contain 1 to 128 printable ASCII characters.");
        }
    }

    private String requestHash(TransferRequest request) {
        String canonical = request.sourceAccountId() + "\n"
                + request.destinationAccountId() + "\n"
                + request.amountMinor() + "\n"
                + request.currency();
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    private record AccountRow(UUID id, String currency, long balanceMinor) {
    }

    private record IdempotencyRecord(String requestHash, UUID transferId) {
    }
}
