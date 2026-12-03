# Payment Platform

A portfolio project for exploring reliable backend design in a payment-ledger domain. It demonstrates transaction correctness, concurrency control, idempotency, durable event staging, and operational design.

> **Status:** Transfer core implemented; runtime verification is pending. The repository now contains a PostgreSQL schema migration, seeded synthetic accounts, account lookup, transfer creation and lookup, and a transactional outbox record.
>
> **Educational demo only.** This project does not connect to banks, payment networks, or real funds. Do not use it to process real transactions or store real payment data.

## Project goal

Build a locally runnable payment ledger API where synthetic users can inspect accounts, make transfers, and inspect transfer history. Every successful transfer must preserve the ledger’s accounting invariants, including when requests are retried or competing requests run concurrently.

The service uses Java 25, Spring Boot 4.2, PostgreSQL, JDBC, and Flyway migrations. Docker Compose provides the local environment.

## Implemented

- PostgreSQL tables for accounts, transfers, ledger entries, idempotency records, and outbox events.
- Two pre-seeded synthetic USD accounts for the local demo.
- `GET /v1/accounts/{accountId}` for current account balance.
- `POST /v1/transfers` with same-currency validation, a sufficient-funds check, ordered account row locks, and one database transaction for postings.
- `GET /v1/transfers/{transferId}` for transfer retrieval.
- Source-account-scoped idempotency keys with original-result replay and mismatch rejection.
- A `TransferPosted` outbox event committed with each transfer. A publisher and consumer are future work.
- Actuator health and readiness endpoints; readiness includes the database check.

## Core invariants

1. Every posted transfer writes one debit and one credit for the same amount and currency.
2. Debit and credit entries sum to zero.
3. Source and destination accounts are distinct and have matching currencies.
4. Successful transfers cannot overdraw the source account.
5. The transfer, balance projection updates, ledger postings, idempotency result, and outbox event commit together or roll back together.
6. A successful request retried with the same key and body returns the original transfer without posting again.
7. Reusing a committed key with different request content is rejected.
8. Ledger entries are append-only; corrections require compensating entries.

Amounts use integer minor units rather than floating-point values. Currency codes are currently constrained to three uppercase letters; the demo seeds and uses USD only. No currency conversion is performed.

## Run locally

The intended quick start is:

```bash
docker compose up --build
```

On startup, Flyway applies the schema migration and seeds two synthetic accounts. Compose uses disposable local-only credentials by default. Do not put real secrets or payment data in this project.

Check service health:

```bash
curl http://localhost:8080/actuator/health/readiness
```

Read the seeded source account:

```bash
curl http://localhost:8080/v1/accounts/8b8e8e7e-6bb1-4a3e-8ac4-96a220000001
```

Create a demo transfer (USD 25.00 in minor units):

```bash
curl -i http://localhost:8080/v1/transfers \
  -H 'Content-Type: application/json' \
  -H 'Idempotency-Key: demo-transfer-0001' \
  -d '{
    "sourceAccountId": "8b8e8e7e-6bb1-4a3e-8ac4-96a220000001",
    "destinationAccountId": "8b8e8e7e-6bb1-4a3e-8ac4-96a220000002",
    "amountMinor": 2500,
    "currency": "USD"
  }'
```

Repeat the same request with the same key to receive the stored transfer result. Build and runtime behavior have not yet been verified in this milestone.

## Architecture

The API locks both account rows in database UUID order to reduce transfer deadlocks. It updates account balance projections and writes both ledger postings, the transfer, the idempotency record, and the outbox event in a single transaction.

See [architecture](docs/architecture.md), [API contract](docs/api-contract.md), and [data model](docs/data-model.md).

## Roadmap

1. Project definition and invariants — **complete**
2. Domain model and API contract — **complete**
3. Service and database scaffold — **complete**
4. Atomic transfers, idempotency, and concurrency safety — **implemented; runtime verification pending**
5. Outbox publication and an idempotent consumer — **next**
6. Observability, failure recovery, and performance evidence
7. Documentation and portfolio release

## License

License to be selected before the first public code release.
