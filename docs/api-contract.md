# Transfer API contract

This contract describes the local portfolio API. Account lookup, transfer creation and retrieval, and ledger reconciliation are implemented. Ledger-history pagination remains planned.

## Conventions

- Base path: `/v1`
- Content type: `application/json`
- IDs: UUID strings
- Timestamps: RFC 3339 UTC
- Amounts: positive integer minor units in a three-uppercase-letter currency code; never floating point
- No authentication in the local synthetic-data demo; this is not suitable for real users or payment data
- Error bodies use a stable `code`, human-readable `message`, and optional `details`

## Create a transfer

`POST /v1/transfers`

Required header:

- `Idempotency-Key`: 1–128 printable ASCII characters. The key is scoped to the source account.

Request:

```http
POST /v1/transfers HTTP/1.1
Content-Type: application/json
Idempotency-Key: payroll-demo-2027-0001
```

```json
{
  "sourceAccountId": "8b8e8e7e-6bb1-4a3e-8ac4-96a220000001",
  "destinationAccountId": "8b8e8e7e-6bb1-4a3e-8ac4-96a220000002",
  "amountMinor": 2500,
  "currency": "USD"
}
```

A successful first submission returns `201 Created` and a `Location: /v1/transfers/{transferId}` header:

```json
{
  "transferId": "d7f1b3a0-5230-49db-b5d4-c514e1800001",
  "status": "POSTED",
  "sourceAccountId": "8b8e8e7e-6bb1-4a3e-8ac4-96a220000001",
  "destinationAccountId": "8b8e8e7e-6bb1-4a3e-8ac4-96a220000002",
  "amountMinor": 2500,
  "currency": "USD",
  "createdAt": "2027-01-05T10:15:30Z"
}
```

A retry with the same key and same normalized request returns the original transfer with `200 OK` and `Idempotency-Replayed: true`. Reuse of a committed key with different request content returns `409 Conflict` with code `IDEMPOTENCY_KEY_REUSED`.

A request rejected before posting—for example, because the source has insufficient funds—does not create a transfer or consume the idempotency key. The client may retry the same request and key later.

## Read a transfer

`GET /v1/transfers/{transferId}`

Returns `200 OK` and the transfer representation shown above, or `404 Not Found` when the ID does not exist.

## Read an account

`GET /v1/accounts/{accountId}`

Returns a synthetic account summary:

```json
{
  "accountId": "8b8e8e7e-6bb1-4a3e-8ac4-96a220000001",
  "currency": "USD",
  "balanceMinor": 97500
}
```

The seeded source account starts at 100000 minor units. The balance is updated in the transfer transaction alongside ledger postings. Ledger entries remain the audit source and must reconcile to the projection.

## Reconcile ledger projections

`GET /v1/operations/reconciliation`

Returns a read-only report. A balanced result means every current account balance equals its stored opening balance plus its ledger postings, and every posted transfer has one matching debit and credit that sum to zero.

```json
{
  "balanced": true,
  "accountCount": 2,
  "accountBalanceMismatches": 0,
  "transferCount": 0,
  "transferInvariantViolations": 0,
  "checkedAt": "2027-01-05T10:15:30Z"
}
```

The report is an educational diagnostic, not an accounting certification. It currently scans all accounts and transfers, so it is intended for the small local demo dataset.

Prometheus metrics are exposed at `/actuator/prometheus`. Actuator details and this API are not authenticated; keep the demo bound to a trusted local environment.

## Read account ledger history

`GET /v1/accounts/{accountId}/ledger-entries?limit=50&cursor={opaqueCursor}`

Returns newest-first entries and an optional next cursor. This endpoint is planned but not implemented yet. The intended first release caps `limit` at 100. Each entry will include its ID, transfer ID, signed amount in minor units, currency, and creation time. A debit is negative; a credit is positive.

## Validation and error responses

| HTTP status | Error code | Meaning |
| --- | --- | --- |
| `400` | `INVALID_REQUEST` | Malformed JSON, missing required field/header, invalid UUID, non-positive amount, or malformed key |
| `404` | `ACCOUNT_NOT_FOUND` / `TRANSFER_NOT_FOUND` | Requested resource is absent |
| `409` | `IDEMPOTENCY_KEY_REUSED` | A committed key was reused with a different normalized request |
| `422` | `INSUFFICIENT_FUNDS` | Source account cannot cover the transfer |
| `422` | `TRANSFER_NOT_ALLOWED` | Same source and destination or currency mismatch |
| `500` | `INTERNAL_ERROR` | Unexpected failure; response contains no stack trace or database details |

Example:

```json
{
  "code": "INSUFFICIENT_FUNDS",
  "message": "The source account does not have sufficient funds."
}
```

## Atomicity and retry guarantees

A successful transfer, its debit and credit entries, account-balance updates, idempotency result, and outbox event are committed in one database transaction. If the transaction rolls back, none of these records become visible. The same idempotency key used concurrently must result in at most one posted transfer.

The API is synchronous for the first release: `201 Created` means the transfer is committed to the local database. It does not mean any external payment was made.

## Deliberate omissions

There is no account creation endpoint, authentication, external payment integration, currency conversion, fees, refunds, or asynchronous transfer state. Accounts are seeded with synthetic data. Currency syntax is validated, but the demo does not yet check codes against an authoritative ISO 4217 list.
