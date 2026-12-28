# Architecture and initial design decisions

This document records the system boundary and current design for the portfolio payment platform. The API, PostgreSQL schema, transfer transaction, outbox publisher, local consumer projection, and reconciliation endpoint are implemented in source. Transfer posting and idempotency are checked by `TransferInvariantTests`. Outbox delivery, duplicate consumption, retry delay, lease recovery, and dead-letter replay are checked by `OutboxDeliveryTests`. Reconciliation, Prometheus scraping, and V2 migration of a representative pre-existing V1 database are checked by `ReconciliationAndMetricsTests` and `V2MigrationTests`.

## System boundary

The platform accepts an internal transfer request from a client. It validates the request, records the transfer and its two ledger postings in PostgreSQL, and stores an event in the outbox in the same database transaction. A separate publisher delivers the event to one consumer.

The system does not connect to external payment rails, banks, cards, or real customer accounts.

## Initial components

| Component | Responsibility |
| --- | --- |
| Spring Boot API | Validate transfer commands, expose account and history endpoints, return stable request errors |
| PostgreSQL | Persist accounts, transfer state, ledger postings, idempotency records, and outbox messages |
| Outbox publisher | Find committed, unpublished events and deliver them with retry |
| Event consumer | Demonstrate safe handling of duplicate transfer events |
| Docker Compose | Start the API and database for local development |

The transfer path writes an outbox event. A scheduled worker claims due events in small batches using `FOR UPDATE SKIP LOCKED` and a short lease. It publishes a Spring application event and marks the outbox row published in one database transaction. The synchronous consumer writes a `TransferPosted` projection in that transaction. A crash rolls the acknowledgement and projection back together; retry delivery is safe because the projection is keyed by event ID. This local adapter demonstrates the transaction boundary without claiming broker durability.

## Transfer transaction

A successful transfer should follow one database transaction:

1. Validate amount, currency, account identifiers, and idempotency key.
2. Claim or find the idempotency record.
3. Lock both account rows using PostgreSQL UUID order, so competing transfers acquire the same accounts in a consistent order.
4. Verify that the source has sufficient available funds.
5. Insert the transfer and its debit and credit ledger entries.
6. Insert the corresponding outbox event.
7. Commit and return the stored result.

If any step fails, roll back the complete transaction. Deterministic account lock ordering reduces deadlock risk when concurrent transfers touch the same pair of accounts. The implementation uses the database's default READ COMMITTED isolation level and row locks. `TransferInvariantTests` covers posting, replay, insufficient funds, currency mismatch, and competing transfers, including opposite-direction transfers.

## Data and accounting rules

- Store monetary amounts as integer minor units with an explicit currency code.
- Each posted transfer has exactly two postings: one debit and one credit.
- Posting amounts are signed from the ledger’s perspective and sum to zero per transfer.
- Ledger postings are immutable after insertion.
- Corrections are modeled as new compensating transfers rather than edits to prior postings.
- The account balance is materialized for efficient reads. Transfer posting updates it atomically with ledger entries. Ledger postings remain the audit source and must reconcile to the projection.

## Idempotency behavior

- A key is scoped to the client or account boundary selected during API design.
- The first valid request stores its key, a request fingerprint, and its final response.
- A retry with the same key and same request returns the original result.
- A retry with the same key but different request content returns a conflict.
- Concurrent requests with the same key must not both post a transfer.

The API uses a 1–128 printable ASCII key scoped to the source account; successful requests are replayed and body mismatches conflict. Key retention policy remains to be defined.

## Event delivery

The transfer event is written to the outbox inside the same transaction as the transfer. The publisher can retry delivery after a crash, so delivery is at least once. Consumers use a stable event identifier to make processing idempotent.

The implementation uses a database-backed publisher and a local consumer. Failed deliveries use exponential backoff capped at one hour. Events that exceed the configured attempt limit are marked dead-lettered for operator inspection. `OutboxDeliveryTests` covers successful delivery, duplicate `event_id` consumption, retry delay, lease expiry, and dead-letter recovery on disposable PostgreSQL 18.7. A broker such as Kafka remains an optional extension.

## Initial failure cases to demonstrate

- Insufficient balance: no transfer, ledger, or outbox record is posted.
- Database error midway: the complete transfer transaction rolls back.
- Duplicate request: return the previously stored outcome without a second posting.
- Same key with changed body: reject the request.
- Concurrent debit attempts: at most the affordable set of transfers succeeds.
- Publisher outage: committed outbox records remain available for retry.
- Duplicate event delivery: consumer applies the event once.

## Local developer experience

The target local setup is `docker compose up --build`. Flyway creates the schema and synthetic seed accounts on startup. The service exposes account and transfer endpoints, a ledger reconciliation report, health/readiness, and Prometheus metrics; an OpenAPI page has not been added. No real secrets or payment data belong in the repository.

## Decisions to revisit

- The exact Java/Spring Boot baseline and dependency management.
- Whether account balances are derived on read or maintained as a transactional projection.
- Account locking versus optimistic concurrency control.
- Outbox polling and delivery semantics.
- Whether a broker is justified for this portfolio scope.
- License selection before the first code release.
