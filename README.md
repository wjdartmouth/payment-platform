# Payment Platform

A portfolio project for exploring reliable backend design in a payment-ledger domain. The project is intended to demonstrate systems thinking relevant to high-throughput financial services: transaction correctness, concurrency, idempotency, durable event delivery, observability, and measured performance.

> **Status:** Week 3 — Java/Spring Boot service and PostgreSQL development scaffold added. Transfer operations and database schema are not implemented yet.
>
> **Educational demo only.** This project does not connect to banks, payment networks, or real funds. Do not use it to process real transactions or store real payment data.

## Project goal

Build a locally runnable payment ledger API where synthetic users can create accounts, make transfers, and inspect transaction history. Every transfer must preserve the ledger’s accounting invariants, including when requests are retried or competing requests run concurrently.

The project will use Java with Spring Boot and PostgreSQL. Docker Compose will provide a repeatable local environment. A transactional outbox and one asynchronous consumer will demonstrate reliable event publication. A message broker is a later option, after the core transfer path is correct.

## Scope

- Create synthetic accounts and query account balances and ledger history.
- Transfer a positive amount between two accounts in the same currency.
- Record each transfer as balanced debit and credit ledger entries.
- Make transfer requests idempotent using a caller-provided idempotency key.
- Prevent overspending and preserve correctness under concurrent transfers.
- Publish committed transfer events through a transactional outbox.
- Add operational documentation, observability, and reproducible performance measurements.

## Non-goals

- Real payment processing, card or bank integrations, or movement of real money.
- Authentication for real users, customer identity verification, or regulatory compliance.
- Foreign exchange, fees, refunds, chargebacks, or payment settlement.
- Production deployment or claims of production readiness.
- Building a large microservice fleet before the correctness of the ledger is established.

## Core invariants

1. Every posted transfer has one debit and one credit entry for the same amount and currency.
2. The debit and credit entries for a transfer sum to zero.
3. A transfer’s source and destination accounts are distinct and use the same currency.
4. No successful transfer leaves an account with a negative available balance.
5. A transfer and its ledger entries commit atomically, or none of them do.
6. Repeating the same idempotency key and request returns the original result without posting again.
7. Reusing an idempotency key with a different request is rejected.
8. Posted ledger entries are append-only; corrections use explicit compensating entries.

Amounts will be represented in integer minor units (for example, cents or yen) rather than floating-point numbers. The initial model supports one currency per transfer and does not perform currency conversion.

## Architecture sketch

```mermaid
flowchart LR
  Client["API client"] --> Api["Spring Boot API"]
  Api --> Db[("PostgreSQL")]
  Db --> Ledger["Ledger and transfer records"]
  Db --> Outbox["Transactional outbox"]
  Outbox --> Worker["Outbox publisher"]
  Worker --> Consumer["Transfer event consumer"]
```

The API writes the transfer, both ledger entries, and an outbox event in one database transaction. A background publisher delivers committed outbox events to a consumer. The publisher may deliver an event more than once, so consumers must be idempotent.

See [Architecture and decisions](docs/architecture.md) for design boundaries and consistency notes.

## Run locally

The scaffold and local PostgreSQL environment are ready. Start them with:

```bash
docker compose up --build
```

The service exposes Actuator health endpoints at `http://localhost:8080/actuator/health` and `http://localhost:8080/actuator/health/readiness`. Readiness checks PostgreSQL connectivity. There are no transfer endpoints or database migrations yet. Compose uses disposable local-only credentials by default; do not use real secrets or data.

## Planned stack

- Java 25 and Spring Boot 4.2
- PostgreSQL with versioned schema migrations
- Docker Compose for local development
- Transactional outbox; broker-backed delivery is a stretch goal
- Structured logs, health/readiness endpoints, and basic service metrics
- AI-assisted development documented with human review and verification

## Development roadmap

1. Project definition and invariants — **complete**
2. Domain model and API contract — **complete**
3. Service and database scaffold — **complete**
4. Atomic transfers, idempotency, and concurrency safety — **next**
4. Atomic transfers, idempotency, and concurrency safety
5. Outbox publication and an idempotent consumer
6. Observability, failure recovery, and performance evidence
7. Documentation and portfolio release

## License

License to be selected before the first code release.
