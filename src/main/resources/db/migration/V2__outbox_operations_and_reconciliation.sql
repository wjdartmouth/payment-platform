-- Preserve the ledger's historical starting point, including databases that
-- already contain transfers when this migration is applied.
ALTER TABLE accounts ADD COLUMN opening_balance_minor BIGINT;
UPDATE accounts AS account
SET opening_balance_minor = account.balance_minor - COALESCE(
    (SELECT SUM(entry.amount_minor)
     FROM ledger_entries AS entry
     WHERE entry.account_id = account.id),
    0);
ALTER TABLE accounts ALTER COLUMN opening_balance_minor SET NOT NULL;
ALTER TABLE accounts
    ADD CONSTRAINT accounts_opening_balance_nonnegative
    CHECK (opening_balance_minor >= 0);

ALTER TABLE outbox_events
    ADD COLUMN next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    ADD COLUMN lease_until TIMESTAMPTZ,
    ADD COLUMN dead_lettered_at TIMESTAMPTZ,
    ADD COLUMN last_error VARCHAR(500);

CREATE INDEX outbox_due_events_idx
    ON outbox_events (next_attempt_at, created_at, id)
    WHERE published_at IS NULL AND dead_lettered_at IS NULL;

CREATE TABLE transfer_posted_projection (
    event_id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL UNIQUE REFERENCES transfers(id),
    payload JSONB NOT NULL,
    processed_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);
