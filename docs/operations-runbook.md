# Local operations runbook

This runbook is for the synthetic local demo only. The service has no authentication, external payment rail, or production secrets management. Do not expose it to the public internet or use real payment data.

## Start and inspect

Start the API and PostgreSQL with `docker compose up --build`. On a clean database volume, Flyway applies V1 and V2 before the API reports ready. Readiness is available at `http://localhost:8080/actuator/health/readiness` and includes the application readiness state and the database check; a successful response is HTTP 200 with status `UP`. Prometheus metrics are at `http://localhost:8080/actuator/prometheus`. Run `curl http://localhost:8080/v1/operations/reconciliation` to compare account balances with ledger postings and inspect per-transfer debit/credit invariants.

## Reconciliation

`GET /v1/operations/reconciliation` is a read-only diagnostic for the small local demo dataset. A balanced report means every account balance equals `opening_balance_minor` plus its ledger postings, and every posted transfer has one matching debit and credit that sum to zero. The JSON fields are `balanced`, `accountCount`, `accountBalanceMismatches`, `transferCount`, `transferInvariantViolations`, and `checkedAt`.

On disposable PostgreSQL 18.7:

- a clean database with only the two seeded accounts returned HTTP 200, `balanced=true`, `accountBalanceMismatches=0`, `transferInvariantViolations=0`, and `transferCount=0`
- after valid transfers, the same endpoint stayed balanced and reported the posted `transferCount`
- a direct update to `accounts.balance_minor` returned `balanced=false` and `accountBalanceMismatches > 0`
- removing one ledger posting returned `balanced=false` and `transferInvariantViolations > 0`

Restore disposable test data after a deliberate discrepancy. This report is not an accounting certification.

## V2 migration on a pre-existing V1 database

Flyway V2 is written for databases that already contain V1 transfers. On a fresh PostgreSQL 18.7 database, applying only V1, inserting representative seeded and custom accounts with posted-transfer balances, matching `transfers` and `ledger_entries` rows, and pre-existing `outbox_events` rows, then applying V2:

- recorded Flyway versions `1` and `2`
- backfilled `accounts.opening_balance_minor` to the pre-transfer openings (`100000` / `25000` for the seeded accounts, and the custom openings used in the check)
- added `next_attempt_at`, `lease_until`, `dead_lettered_at`, and `last_error` on `outbox_events`
- created `transfer_posted_projection`
- left reconciliation balanced after the upgrade

V2 sets `next_attempt_at` to the current time for existing outbox rows, so unpublished V1 events become due and can be delivered into `transfer_posted_projection`.

## Outbox behavior

The worker polls every second by default and claims at most 25 due events per batch. `OUTBOX_POLL_INTERVAL_MS`, `OUTBOX_BATCH_SIZE`, and `OUTBOX_MAX_ATTEMPTS` can tune those values for local experiments. Claims use database leases and `SKIP LOCKED`, so multiple API instances do not intentionally claim the same live lease. A process crash leaves the row eligible again after the 30-second lease expires.

A successful `TransferPosted` delivery writes one `transfer_posted_projection` row, sets `published_at`, clears `lease_until` and `last_error`, and increments `payment.outbox.published`. Re-delivering the same `event_id` keeps that single projection row.

Failed delivery increments `attempt_count`, clears `lease_until`, records `last_error`, increments `payment.outbox.failed`, and schedules `next_attempt_at` to `min(3600, 2^attempt_count)` seconds in the future. After the first failure that delay is 2 seconds; after the second it is 4 seconds, then 8, 16, 32, 64, and 128 seconds. The publisher waits until `next_attempt_at` before reclaiming the row. After eight attempts by default, `dead_lettered_at` is set, `payment.outbox.dead_lettered` increments, and later polls skip the row. Inspect rows locally with:

```sql
SELECT id, aggregate_id, event_type, attempt_count, next_attempt_at,
       dead_lettered_at, last_error
FROM outbox_events
WHERE published_at IS NULL
ORDER BY created_at, id;
```

The `TransferPosted` consumer writes a projection in the same transaction that acknowledges the outbox message. An unpublished row with a future `lease_until` is skipped. After that lease expires, the next poll reclaims the row, increments `attempt_count`, and can deliver it.

To retry a dead-lettered event after correcting the local issue, clear its dead-letter marker and error, set `next_attempt_at` to the current time, and preserve its event ID, payload, and `attempt_count`:

```sql
UPDATE outbox_events
SET dead_lettered_at = NULL,
    last_error = NULL,
    next_attempt_at = CURRENT_TIMESTAMP,
    lease_until = NULL
WHERE id = '<event-uuid>' AND published_at IS NULL;
```

That statement preserves `attempt_count`. On disposable PostgreSQL 18.7, a corrected `TransferPosted` payload then published on the next poll: `attempt_count` became 9, `published_at` was set, and one projection row was written. If the payload was still invalid, the next claim incremented `attempt_count` to 9 and immediately dead-lettered the row again, because 9 is already at or above the default retry limit of 8. Later polls skipped it. Correct the event before running the recovery SQL.

This manual SQL procedure is for disposable local data. A hosted system needs an authenticated administrative workflow, access control, audit history, and operator review before replay.

## Metrics to watch

- `payment.outbox.published` counts successfully acknowledged events, tagged by event type.
- `payment.outbox.failed` counts delivery failures, tagged by event type.
- `payment.outbox.dead_lettered` counts events moved to the dead-letter state.
- `payment.reconciliation.checks` counts reconciliation results tagged as `balanced` or `imbalanced`.
- Spring Boot also exposes standard HTTP server, JVM, and datasource pool metrics.

`GET /actuator/prometheus` returned HTTP 200 in Prometheus text format. After balanced and imbalanced reconciliation checks, the scrape included `payment_reconciliation_checks_total` with `result="balanced"` and `result="imbalanced"`, along with `http_server_requests`, `jvm_memory_used_bytes`, `jdbc_connections`, and `payment_outbox_published_total`.

The counters are process-local; the durable source for pending and dead-lettered work is PostgreSQL. The demo does not include alert rules or a metrics backend.

## Backup and restore

For a disposable environment, remove the stack with `docker compose down -v`; this deletes its database volume and all synthetic demo activity. If experimenting with data that must be retained, use PostgreSQL's `pg_dump` and restore commands before changing the schema or volume. The repository does not yet provide a tested backup schedule or disaster-recovery objective.

## Release checklist

- Install Java 25, Maven 3.9+, and Docker Compose v2.
- Run `mvn test` with Docker available. The suite applies Flyway on disposable PostgreSQL 18.7 and checks transfer posting, same-key replay, key/body mismatch, insufficient funds, currency mismatch, competing transfers, outbox delivery, consumer deduplication, retry delay, lease expiry and recovery, dead-letter recovery, balanced and imbalanced reconciliation, Prometheus scraping, and V2 migration of a representative pre-existing V1 database.
- Start a clean database and confirm Flyway applies V1 and V2.
- Build and start the API, then confirm readiness, one successful transfer, same-key replay, a balanced reconciliation response, and a Prometheus scrape that includes `payment_reconciliation_checks_total`.
- Confirm a posted transfer eventually has one row in `transfer_posted_projection` and a non-null `published_at` in `outbox_events`.
- Choose and add a license before describing the repository as an open-source release.
- Keep local-only credentials, real secrets, and real payment data out of the repository.
