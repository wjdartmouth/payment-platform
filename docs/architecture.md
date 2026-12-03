# Architecture and initial design decisions

This document records the initial system boundary for the portfolio payment platform. It is a design proposal for the first implementation, not a claim that the components already exist.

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

Start with the API and PostgreSQL. Add the publisher and consumer only after the database-backed transfer path preserves its invariants.

## Transfer transaction

A successful transfer should follow one database transaction:

1. Validate amount, currency, account identifiers, and idempotency key.
2. Claim or find the idempotency record.
3. Lock the affected accounts in a deterministic order, or use another explicitly documented concurrency strategy.
4. Verify that the source has sufficient available funds.
5. Insert the transfer and its debit and credit ledger entries.
6. Insert the corresponding outbox event.
7. Commit and return the stored result.

If any step fails, roll back the complete transaction. Deterministic account lock ordering reduces deadlock risk when concurrent transfers touch the same pair of accounts. The implementation will document and test the selected isolation and locking behavior in the relevant milestone.

## Data and accounting rules

- Store monetary amounts as integer minor units with an explicit currency code.
- Each posted transfer has exactly two postings: one debit and one credit.
- Posting amounts are signed from the ledger’s perspective and sum to zero per transfer.
- Ledger postings are immutable after insertion.
- Corrections are modeled as new compensating transfers rather than edits to prior postings.
- The account balance may be materialized for efficient reads, but ledger postings remain the audit source. If materialized, update it atomically with postings and verify it against ledger totals.

## Idempotency behavior

- A key is scoped to the client or account boundary selected during API design.
- The first valid request stores its key, a request fingerprint, and its final response.
- A retry with the same key and same request returns the original result.
- A retry with the same key but different request content returns a conflict.
- Concurrent requests with the same key must not both post a transfer.

The API contract milestone will settle key format, retention policy, and response behavior before implementation.

## Event delivery

The transfer event is written to the outbox inside the same transaction as the transfer. The publisher can retry delivery after a crash, so delivery is at least once. Consumers use a stable event identifier to make processing idempotent.

The first implementation can use a database-backed publisher and a local consumer. A broker such as Kafka is an optional extension after failure and duplicate-delivery behavior is demonstrated.

## Initial failure cases to demonstrate

- Insufficient balance: no transfer, ledger, or outbox record is posted.
- Database error midway: the complete transfer transaction rolls back.
- Duplicate request: return the previously stored outcome without a second posting.
- Same key with changed body: reject the request.
- Concurrent debit attempts: at most the affordable set of transfers succeeds.
- Publisher outage: committed outbox records remain available for retry.
- Duplicate event delivery: consumer applies the event once.

## Local developer experience

The target local setup is `docker compose up --build`. It will start the API and PostgreSQL with synthetic seed data, then expose the API documentation page and health/readiness endpoints. No real secrets or payment data belong in the repository.

## Decisions to revisit

- The exact Java/Spring Boot baseline and dependency management.
- Whether account balances are derived on read or maintained as a transactional projection.
- Account locking versus optimistic concurrency control.
- Outbox polling and delivery semantics.
- Whether a broker is justified for this portfolio scope.
- License selection before the first code release.
