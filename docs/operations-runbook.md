# Local operations runbook

This runbook is for the synthetic local demo only. The service has no authentication, external payment rail, or production secrets management. Do not expose it to the public internet or use real payment data.

## Start and inspect

Start the API and PostgreSQL with `docker compose up --build`. On a clean database volume, Flyway applies V1 and V2 before the API reports ready. Readiness is available at `http://localhost:8080/actuator/health/readiness` and includes the application readiness state and the database check; a successful response is HTTP 200 with status `UP`. Prometheus metrics are at `http://localhost:8080/actuator/prometheus`. Run `curl http://localhost:8080/v1/operations/reconciliation` to compare account balances with ledger postings and inspect per-transfer debit/credit invariants.

## Outbox behavior

The worker polls every second by default and claims at most 25 due events per batch. `OUTBOX_POLL_INTERVAL_MS`, `OUTBOX_BATCH_SIZE`, and `OUTBOX_MAX_ATTEMPTS` can tune those values for local experiments. Claims use database leases and `SKIP LOCKED`, so multiple API instances do not intentionally claim the same live lease. A process crash leaves the row eligible again after the 30-second lease expires.

Failed delivery is retried with exponential delay capped at one hour. After eight attempts by default, an event is marked dead-lettered and is excluded from automatic delivery. Inspect rows locally with:

```sql
SELECT id, aggregate_id, event_type, attempt_count, next_attempt_at,
       dead_lettered_at, last_error
FROM outbox_events
WHERE published_at IS NULL
ORDER BY created_at, id;
```

The `TransferPosted` consumer writes a projection in the same transaction that acknowledges the outbox message. To retry a dead-lettered event after correcting the local issue, clear its dead-letter marker and error, set `next_attempt_at` to the current time, and preserve its event ID and payload:

```sql
UPDATE outbox_events
SET dead_lettered_at = NULL,
    last_error = NULL,
    next_attempt_at = CURRENT_TIMESTAMP,
    lease_until = NULL
WHERE id = '<event-uuid>' AND published_at IS NULL;
```

This manual SQL procedure is for disposable local data. A hosted system needs an authenticated administrative workflow, access control, audit history, and operator review before replay.

## Metrics to watch

- `payment.outbox.published` counts successfully acknowledged events, tagged by event type.
- `payment.outbox.failed` counts delivery failures, tagged by event type.
- `payment.outbox.dead_lettered` counts events moved to the dead-letter state.
- `payment.reconciliation.checks` counts reconciliation results tagged as `balanced` or `imbalanced`.
- Spring Boot also exposes standard HTTP server, JVM, and datasource pool metrics.

The counters are process-local; the durable source for pending and dead-lettered work is PostgreSQL. The demo does not include alert rules or a metrics backend.

## Backup and restore

For a disposable environment, remove the stack with `docker compose down -v`; this deletes its database volume and all synthetic demo activity. If experimenting with data that must be retained, use PostgreSQL's `pg_dump` and restore commands before changing the schema or volume. The repository does not yet provide a tested backup schedule or disaster-recovery objective.

## Release checklist

- Install Java 25, Maven 3.9+, and Docker Compose v2.
- Run `mvn test` with Docker available. The suite applies Flyway on disposable PostgreSQL 18.7 and checks transfer posting, same-key replay, key/body mismatch, insufficient funds, currency mismatch, and competing transfers. It does not exercise outbox failure handling or an imbalanced reconciliation.
- Start a clean database and confirm Flyway applies V1 and V2.
- Build and start the API, then confirm readiness, one successful transfer, same-key replay, and a balanced reconciliation response.
- Confirm a posted transfer eventually has one row in `transfer_posted_projection` and a non-null `published_at` in `outbox_events`.
- In a disposable database, exercise a malformed or unsupported event and inspect retry scheduling and dead-letter behavior before treating those paths as verified.
- Choose and add a license before describing the repository as an open-source release.
- Keep local-only credentials, real secrets, and real payment data out of the repository.
