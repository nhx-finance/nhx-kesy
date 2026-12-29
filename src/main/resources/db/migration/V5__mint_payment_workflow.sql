-- Payment-gated mint workflow, idempotent execution attempts and append-only audit log.
-- Compatible with a fresh V1 -> V2 -> V5 chain and a legacy database baselined at V1.

ALTER TABLE mints ADD COLUMN IF NOT EXISTS tokens_amount NUMERIC(19, 8);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS tokens_minted NUMERIC(19, 8);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS payment_provider VARCHAR(40);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS provider_receipt VARCHAR(100);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS paid_amount_kes NUMERIC(19, 2);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS paid_at TIMESTAMPTZ;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS payment_expires_at TIMESTAMPTZ;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS payment_confirmed_by UUID;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS approver_id UUID;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS approved_at TIMESTAMPTZ;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS executor_id UUID;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS execution_started_at TIMESTAMPTZ;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS completed_at TIMESTAMPTZ;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS mint_transaction_id VARCHAR(128);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS transfer_transaction_id VARCHAR(128);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS failure_reason VARCHAR(500);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS rejection_reason VARCHAR(500);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS status_before_reconciliation VARCHAR(40);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS client_idempotency_key VARCHAR(128);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS client_request_hash VARCHAR(64);
ALTER TABLE mints ADD COLUMN IF NOT EXISTS reconciled_by UUID;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS reconciled_at TIMESTAMPTZ;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS version BIGINT NOT NULL DEFAULT 0;
ALTER TABLE mints ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ;

UPDATE mints SET created_at = CURRENT_TIMESTAMP WHERE created_at IS NULL;
ALTER TABLE mints ALTER COLUMN created_at TYPE TIMESTAMPTZ USING created_at AT TIME ZONE 'UTC';

-- Legacy status mapping:
-- PENDING and legacy CONFIRMED -> PAYMENT_PENDING (legacy "CONFIRMED" was an unverified manual flag;
-- finance must record a real provider receipt via payment confirmation before approval).
-- MINTED -> MINT_CONFIRMED, TRANSFERRED -> COMPLETED.
UPDATE mints SET status = CASE status
    WHEN 'PENDING' THEN 'PAYMENT_PENDING'
    WHEN 'CONFIRMED' THEN 'PAYMENT_PENDING'
    WHEN 'MINTED' THEN 'MINT_CONFIRMED'
    WHEN 'TRANSFERRED' THEN 'COMPLETED'
    ELSE status
END;

UPDATE mints
SET status = 'FAILED',
    failure_reason = COALESCE(failure_reason, 'LEGACY_UNMAPPED_STATUS')
WHERE status NOT IN (
    'REQUESTED', 'PAYMENT_PENDING', 'PAYMENT_CONFIRMED', 'APPROVED', 'MINT_SUBMITTED',
    'MINT_CONFIRMED', 'TRANSFER_SUBMITTED', 'COMPLETED', 'REJECTED', 'FAILED',
    'RECONCILIATION_REQUIRED'
);

-- Historical rows only: backfill token amounts assuming the legacy 1:1 KES peg. New requests
-- always compute tokens_amount from MintProperties.kesToTokenRate and set tokens_minted from chain confirmation.
UPDATE mints SET tokens_amount = amount_kes WHERE tokens_amount IS NULL;
ALTER TABLE mints ALTER COLUMN tokens_amount SET NOT NULL;

UPDATE mints
SET tokens_minted = tokens_amount
WHERE tokens_minted IS NULL AND status IN ('MINT_CONFIRMED', 'COMPLETED');

UPDATE mints SET completed_at = created_at WHERE status = 'COMPLETED' AND completed_at IS NULL;

UPDATE mints SET payment_reference = NULL WHERE payment_reference = '';
WITH ranked AS (
    SELECT id, ROW_NUMBER() OVER (PARTITION BY payment_reference ORDER BY created_at, id) AS rn
    FROM mints WHERE payment_reference IS NOT NULL
)
UPDATE mints m SET payment_reference = NULL FROM ranked r WHERE m.id = r.id AND r.rn > 1;

WITH ranked AS (
    SELECT id, ROW_NUMBER() OVER (PARTITION BY provider_receipt ORDER BY created_at, id) AS rn
    FROM mints WHERE provider_receipt IS NOT NULL
)
UPDATE mints m SET provider_receipt = NULL FROM ranked r WHERE m.id = r.id AND r.rn > 1;

DO $$
DECLARE r RECORD;
BEGIN
    FOR r IN (
        SELECT con.conname
        FROM pg_constraint con
        JOIN pg_class rel ON rel.oid = con.conrelid
        WHERE rel.relname = 'mints' AND con.contype = 'c'
    ) LOOP
        EXECUTE format('ALTER TABLE mints DROP CONSTRAINT IF EXISTS %I', r.conname);
    END LOOP;
END $$;

ALTER TABLE mints ADD CONSTRAINT chk_mints_status CHECK (status IN (
    'REQUESTED', 'PAYMENT_PENDING', 'PAYMENT_CONFIRMED', 'APPROVED', 'MINT_SUBMITTED',
    'MINT_CONFIRMED', 'TRANSFER_SUBMITTED', 'COMPLETED', 'REJECTED', 'FAILED',
    'RECONCILIATION_REQUIRED'
));
ALTER TABLE mints ADD CONSTRAINT chk_mints_amount_kes_positive CHECK (amount_kes > 0);
ALTER TABLE mints ADD CONSTRAINT chk_mints_tokens_amount_nonneg CHECK (tokens_amount >= 0);
ALTER TABLE mints ADD CONSTRAINT chk_mints_tokens_minted_nonneg CHECK (tokens_minted IS NULL OR tokens_minted >= 0);

CREATE UNIQUE INDEX IF NOT EXISTS uk_mints_payment_reference
    ON mints (payment_reference) WHERE payment_reference IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uk_mints_provider_receipt
    ON mints (provider_receipt) WHERE provider_receipt IS NOT NULL;
CREATE UNIQUE INDEX IF NOT EXISTS uk_mints_user_client_idempotency
    ON mints (user_id, client_idempotency_key) WHERE client_idempotency_key IS NOT NULL;
CREATE INDEX IF NOT EXISTS idx_mints_status_created_at ON mints (status, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_mints_payment_expires_at ON mints (payment_expires_at);

CREATE TABLE IF NOT EXISTS mint_audit_events (
    id UUID PRIMARY KEY,
    mint_id UUID NOT NULL,
    from_status VARCHAR(40),
    to_status VARCHAR(40) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    actor_id UUID,
    actor_type VARCHAR(24) NOT NULL,
    attempt_id UUID,
    reason VARCHAR(1000),
    metadata_json TEXT,
    trace_id VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_mint_audit_mint FOREIGN KEY (mint_id) REFERENCES mints (id)
);
CREATE INDEX IF NOT EXISTS idx_mint_audit_mint_created ON mint_audit_events (mint_id, created_at ASC);

CREATE TABLE IF NOT EXISTS mint_execution_attempts (
    id UUID PRIMARY KEY,
    mint_id UUID NOT NULL,
    step VARCHAR(16) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    status VARCHAR(24) NOT NULL,
    attempt_count INTEGER NOT NULL DEFAULT 0,
    transaction_id VARCHAR(128),
    response_body VARCHAR(2000),
    last_error VARCHAR(500),
    next_poll_at TIMESTAMPTZ,
    last_polled_at TIMESTAMPTZ,
    started_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT fk_mint_attempt_mint FOREIGN KEY (mint_id) REFERENCES mints (id),
    CONSTRAINT uk_mint_attempt_step UNIQUE (mint_id, step),
    CONSTRAINT uk_mint_attempt_idem UNIQUE (idempotency_key),
    CONSTRAINT chk_mint_attempt_step CHECK (step IN ('MINT', 'TRANSFER')),
    CONSTRAINT chk_mint_attempt_status CHECK (status IN ('IN_FLIGHT', 'SUCCEEDED', 'UNKNOWN', 'FAILED_FINAL'))
);
CREATE INDEX IF NOT EXISTS idx_mint_attempt_poll ON mint_execution_attempts (status, next_poll_at);

CREATE OR REPLACE FUNCTION prevent_mint_audit_mutation() RETURNS trigger
LANGUAGE plpgsql AS $$
BEGIN
    RAISE EXCEPTION 'mint_audit_events is append-only';
END;
$$;

DROP TRIGGER IF EXISTS trg_mint_audit_immutable ON mint_audit_events;
CREATE TRIGGER trg_mint_audit_immutable
    BEFORE UPDATE OR DELETE ON mint_audit_events
    FOR EACH ROW EXECUTE FUNCTION prevent_mint_audit_mutation();
