# Domain model and relational data model

This records the logical model and initial PostgreSQL schema. The V1 Flyway migration implements the tables, keys, checks, indexes, and synthetic accounts described here; aggregate ledger invariants are enforced by the transfer transaction.

## Domain objects

### Account

A synthetic ledger account with one currency. The first version seeds accounts locally rather than exposing account creation.

- `id`: UUID
- `currency`: three-letter uppercase currency code
- `balance_minor`: non-negative signed 64-bit integer projection of posted entries

### Transfer

A request to move a positive amount between two distinct accounts of the same currency. A successful transfer is posted synchronously.

- `id`: UUID
- `source_account_id`, `destination_account_id`: account references
- `amount_minor`: positive signed 64-bit integer
- `currency`: currency code
- `status`: `POSTED`
- `created_at`: UTC timestamp

### Ledger entry

An immutable posting for one account and one transfer.

- `id`: UUID
- `transfer_id`: transfer reference
- `account_id`: account reference
- `amount_minor`: signed integer; debit is negative, credit is positive
- `currency`: currency code
- `created_at`: UTC timestamp

Each posted transfer has exactly two entries: `-amount_minor` on the source and `+amount_minor` on the destination. Their sum is zero. A uniqueness constraint on `(transfer_id, account_id)` prevents two postings to the same account for a transfer; transfer validation already requires distinct accounts.

### Idempotency record

A record that binds one source-account-scoped key to a normalized request and the result of a successful transfer.

- `source_account_id`
- `key`
- `request_hash`: hash of canonical source, destination, amount, and currency fields
- `transfer_id`: reference to the original successful transfer
- `created_at`

Primary key: `(source_account_id, idempotency_key)`. A retry with the same hash returns the original transfer. A different hash returns a conflict. Records are inserted in the transfer transaction, so rolled-back or rejected requests do not reserve the key.

### Outbox event

An event staged for asynchronous publication in the same transaction as the transfer.

- `id`: UUID event ID
- `aggregate_id`: transfer ID
- `event_type`: initially `TransferPosted`
- `payload`: JSON with `schemaVersion: 1`
- `created_at`, `published_at`: UTC timestamps
- `attempt_count`: non-negative integer

The publisher may send an event more than once. Consumers must deduplicate using the stable event ID.

## Relationships

```mermaid
erDiagram
  ACCOUNT ||--o{ TRANSFER : sends
  ACCOUNT ||--o{ TRANSFER : receives
  TRANSFER ||--|{ LEDGER_ENTRY : posts
  ACCOUNT ||--o{ LEDGER_ENTRY : owns
  TRANSFER ||--o| IDEMPOTENCY_RECORD : requested_by
  TRANSFER ||--o{ OUTBOX_EVENT : emits
```

The transfer-to-ledger relationship is exactly two postings for every committed `POSTED` transfer. A normal foreign key cannot enforce the count or sum by itself; application transaction logic and reconciliation checks must enforce those aggregate invariants.

## Relational constraints

The V1 migration includes:

- Primary keys on all entities.
- Foreign keys from transfers and ledger entries to accounts, idempotency records to transfers, and outbox events to transfers.
- `CHECK (amount_minor > 0)` for transfer amounts.
- `CHECK (amount_minor <> 0)` for ledger postings.
- Unique idempotency key per source account.
- Indexes for transfer history by account and creation time, ledger history by account and creation time, and unpublished outbox polling.
- An index or uniqueness constraint preventing duplicate debit/credit side postings per transfer.
- Currency equality and account distinction enforced in the transfer service while holding the account rows in the chosen concurrency strategy.

## Balance projection and reconciliation

The account balance is maintained as a projection for fast balance checks. Transfer posting updates the source and destination projections and inserts both ledger entries atomically. The initial reconciliation query compares each account's stored balance to the sum of its ledger entries in the account currency.

Any mismatch should fail an explicit reconciliation check and be visible in operational logs. The immutable postings are the audit source; the projection is not independently edited.

## Concurrency implications

The implementation should lock both account rows in a deterministic order before checking and changing balances, or document an equivalent optimistic strategy. The source balance check, balance changes, transfer row, ledger entries, idempotency record, and outbox event must share one database transaction.

For concurrent duplicate keys, the unique constraint is the final arbiter. After a uniqueness conflict, the losing request should read and return the committed result if the request hash matches, or return `IDEMPOTENCY_KEY_REUSED` if it differs.

## Open decisions for Week 3

- Exact migration syntax and column naming.
- Whether currency codes are restricted to a small seeded allowlist.
- The canonical encoding used to compute request hashes.
- Exact ledger-history cursor encoding and ordering.
- Whether database-level triggers are warranted for any invariant.
