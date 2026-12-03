CREATE TABLE accounts (
    id UUID PRIMARY KEY,
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    balance_minor BIGINT NOT NULL CHECK (balance_minor >= 0),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE TABLE transfers (
    id UUID PRIMARY KEY,
    source_account_id UUID NOT NULL REFERENCES accounts(id),
    destination_account_id UUID NOT NULL REFERENCES accounts(id),
    amount_minor BIGINT NOT NULL CHECK (amount_minor > 0),
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    status VARCHAR(16) NOT NULL CHECK (status = 'POSTED'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT transfers_distinct_accounts CHECK (source_account_id <> destination_account_id)
);

CREATE INDEX transfers_source_created_idx
    ON transfers (source_account_id, created_at DESC, id DESC);
CREATE INDEX transfers_destination_created_idx
    ON transfers (destination_account_id, created_at DESC, id DESC);

CREATE TABLE ledger_entries (
    id UUID PRIMARY KEY,
    transfer_id UUID NOT NULL REFERENCES transfers(id),
    account_id UUID NOT NULL REFERENCES accounts(id),
    amount_minor BIGINT NOT NULL CHECK (amount_minor <> 0),
    currency VARCHAR(3) NOT NULL CHECK (currency ~ '^[A-Z]{3}$'),
    entry_side VARCHAR(8) NOT NULL CHECK (entry_side IN ('DEBIT', 'CREDIT')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CONSTRAINT ledger_entry_sign_matches_side CHECK (
        (entry_side = 'DEBIT' AND amount_minor < 0)
        OR (entry_side = 'CREDIT' AND amount_minor > 0)
    ),
    CONSTRAINT ledger_one_side_per_transfer UNIQUE (transfer_id, entry_side),
    CONSTRAINT ledger_one_posting_per_account UNIQUE (transfer_id, account_id)
);

CREATE INDEX ledger_account_created_idx
    ON ledger_entries (account_id, created_at DESC, id DESC);

CREATE TABLE idempotency_records (
    source_account_id UUID NOT NULL REFERENCES accounts(id),
    idempotency_key VARCHAR(128) NOT NULL
        CHECK (length(idempotency_key) BETWEEN 1 AND 128),
    request_hash CHAR(64) NOT NULL,
    transfer_id UUID NOT NULL UNIQUE REFERENCES transfers(id),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (source_account_id, idempotency_key)
);

CREATE TABLE outbox_events (
    id UUID PRIMARY KEY,
    aggregate_id UUID NOT NULL REFERENCES transfers(id),
    event_type VARCHAR(64) NOT NULL,
    payload JSONB NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    published_at TIMESTAMPTZ,
    attempt_count INTEGER NOT NULL DEFAULT 0 CHECK (attempt_count >= 0),
    CONSTRAINT outbox_event_once_per_type UNIQUE (aggregate_id, event_type)
);

CREATE INDEX outbox_unpublished_created_idx
    ON outbox_events (created_at, id)
    WHERE published_at IS NULL;

-- Synthetic accounts used by the local portfolio demo. These are not customer accounts.
INSERT INTO accounts (id, currency, balance_minor) VALUES
    ('8b8e8e7e-6bb1-4a3e-8ac4-96a220000001', 'USD', 100000),
    ('8b8e8e7e-6bb1-4a3e-8ac4-96a220000002', 'USD', 25000);
