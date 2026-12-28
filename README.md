# Payment Platform

A portfolio project for exploring reliable backend design in a payment-ledger domain. It demonstrates transaction correctness, concurrency control, idempotency, durable event staging, and operational design.

> **Status:** Month-two implementation is in place: transfer posting, a retrying transactional outbox publisher, an idempotent event projection, reconciliation, and Prometheus metrics. Local startup is verified: `docker compose up --build` builds on Java 25, Flyway applies V1 and V2, and `GET /actuator/health/readiness` returns HTTP 200 with `{"status":"UP"}`. Transfer posting, same-key replay, key/body mismatch, insufficient funds, currency mismatch, and competing transfers are verified by `mvn test` on PostgreSQL 18.7. Outbox delivery, consumer deduplication, retry delay, lease expiry and recovery, and dead-letter handling are verified by the same suite. Reconciliation on clean and transferred data, detection of a deliberately introduced discrepancy, Prometheus scraping, and V2 migration of a representative pre-existing V1 database are also verified by that suite.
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
- Automated checks for the transfer accounting and idempotency invariants (`mvn test`).
- A versioned `TransferPosted` outbox event committed with each transfer.
- Scheduled outbox polling with row-level leases, `SKIP LOCKED` batching, exponential retry delay, and a dead-letter state after the configured retry limit.
- Idempotent `TransferPosted` projection written in the same transaction as outbox acknowledgement.
- Automated checks for outbox delivery, duplicate consumption, retry delay, lease recovery, and dead-letter replay (`mvn test`).
- `GET /v1/operations/reconciliation` compares account balance projections with the opening balance plus ledger postings and checks transfer posting invariants.
- Automated checks that reconciliation is balanced on clean seeded data and after valid transfers, and that it reports an account-balance mismatch or a missing ledger posting (`mvn test`).
- Prometheus metrics at `/actuator/prometheus`, including Spring HTTP and JVM metrics, outbox delivery counters, and reconciliation results tagged `balanced` or `imbalanced`.
- Automated checks that `/actuator/prometheus` is scrapeable and that Flyway V2 upgrades a representative pre-existing V1 database (`mvn test`).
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

Check service health and metrics:

```bash
curl http://localhost:8080/actuator/health/readiness
curl http://localhost:8080/actuator/prometheus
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

Repeat the same request with the same key to receive the stored transfer result.

## Verify transfer invariants, outbox delivery, and reconciliation

With Java 25, Maven 3.9+, and Docker available:

```bash
mvn --batch-mode test
```

`TransferInvariantTests` starts PostgreSQL 18.7, applies the Flyway migrations, and calls the HTTP API. A passing run shows correct balances, one debit/credit pair per posted transfer, no overdraw, and stable replay:

- a posted transfer moves both balances and writes one debit and one credit that sum to zero
- the same key and body returns the original transfer and does not post again
- the same key with a different body returns `409 IDEMPOTENCY_KEY_REUSED` and leaves the original transfer in place
- insufficient funds returns `422 INSUFFICIENT_FUNDS`, does not change balances, and does not consume the key; spending the exact balance is allowed
- a request currency or account currency mismatch returns `422 TRANSFER_NOT_ALLOWED` and does not post
- competing debits stop at the available balance, and concurrent same-key requests post once

`OutboxDeliveryTests` uses the same disposable PostgreSQL 18.7 setup. A passing run shows:

- a posted transfer produces one `transfer_posted_projection` row, sets `published_at`, and clears `lease_until` and `last_error`
- re-consuming the same `TransferPosted` `event_id` leaves exactly one projection row
- a malformed or unsupported event increments `attempt_count`, records `last_error`, and is not reclaimed before the exponential `next_attempt_at`
- an active lease is skipped, and an expired lease is reclaimed and delivered
- after eight failed attempts the row is dead-lettered and skipped; the runbook recovery SQL publishes a corrected payload, and a still-invalid payload is dead-lettered again on the next failure

`ReconciliationAndMetricsTests` uses the same disposable PostgreSQL 18.7 setup. A passing run shows:

- clean seeded data returns HTTP 200 with `balanced=true`, `accountBalanceMismatches=0`, `transferInvariantViolations=0`, and `transferCount=0`
- two valid transfers leave reconciliation balanced and report `transferCount=2`
- a direct `accounts.balance_minor` edit returns `balanced=false` and `accountBalanceMismatches > 0`
- removing one ledger posting returns `balanced=false` and `transferInvariantViolations > 0`
- `GET /actuator/prometheus` returns HTTP 200 in Prometheus text format and exposes `payment_reconciliation_checks_total` with `result="balanced"` and `result="imbalanced"`, plus Spring HTTP, JVM, datasource, and outbox metrics

`V2MigrationTests` applies only Flyway V1 to a fresh PostgreSQL 18.7 database, inserts representative seeded and custom accounts, posted transfers, matching ledger rows, and pre-existing `outbox_events` rows, then lets startup apply V2. A passing run shows V2 applied cleanly, `opening_balance_minor` backfilled from the posted balances, the V2 outbox columns and `transfer_posted_projection` table present, the pre-existing outbox rows delivered, and a balanced reconciliation result.

These checks passed locally in two consecutive `mvn test` runs.

## Architecture

The API locks both account rows in database UUID order to reduce transfer deadlocks. It updates account balance projections and writes both ledger postings, the transfer, the idempotency record, and the outbox event in a single transaction.

See [architecture](docs/architecture.md), [API contract](docs/api-contract.md), and [data model](docs/data-model.md). See the [January showcase roadmap](docs/showcase-roadmap-jan-2027.md).

Run ledger reconciliation:

```bash
curl http://localhost:8080/v1/operations/reconciliation
```

See [the operations runbook](docs/operations-runbook.md) for outbox recovery, metric names, and local backup guidance.

## Roadmap

1. Project definition and invariants — **complete**
2. Domain model and API contract — **complete**
3. Service and database scaffold — **complete**
4. Atomic transfers, idempotency, and concurrency safety — **verified by `mvn test`**
5. Outbox publication, retry, and idempotent consumer — **verified by `mvn test`**
6. Reconciliation, operational metrics, and recovery guidance — **verified by `mvn test`**
7. Documentation and portfolio release — **month-two release candidate; startup, transfer invariants, outbox delivery, reconciliation, Prometheus scraping, and V2 migration verified; license selection remains**

## License

License to be selected before the first public code release.
