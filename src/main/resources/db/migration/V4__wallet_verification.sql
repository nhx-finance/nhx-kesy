-- Drop every single-column UNIQUE constraint on wallets(wallet_address), including
-- legacy auto-generated constraint names and V1's uk_wallets_wallet_address.
DO $$
DECLARE
    constraint_row RECORD;
BEGIN
    FOR constraint_row IN
        SELECT c.conname
        FROM pg_constraint c
        JOIN pg_class t ON t.oid = c.conrelid
        JOIN pg_namespace n ON n.oid = t.relnamespace
        JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = c.conkey[1]
        WHERE n.nspname = current_schema()
          AND t.relname = 'wallets'
          AND c.contype = 'u'
          AND array_length(c.conkey, 1) = 1
          AND a.attname = 'wallet_address'
    LOOP
        EXECUTE format('ALTER TABLE %I.%I DROP CONSTRAINT %I', current_schema(), 'wallets', constraint_row.conname);
    END LOOP;
END $$;

ALTER TABLE wallets ADD COLUMN IF NOT EXISTS network VARCHAR(40);
ALTER TABLE wallets ADD COLUMN IF NOT EXISTS public_key VARCHAR(256);
ALTER TABLE wallets ADD COLUMN IF NOT EXISTS key_type VARCHAR(16);
ALTER TABLE wallets ADD COLUMN IF NOT EXISTS status VARCHAR(32);
ALTER TABLE wallets ADD COLUMN IF NOT EXISTS verified_at TIMESTAMPTZ;
ALTER TABLE wallets ADD COLUMN IF NOT EXISTS version BIGINT;
ALTER TABLE wallets ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ;

ALTER TABLE wallets ALTER COLUMN wallet_address TYPE VARCHAR(64);

DO $$
BEGIN
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'wallets'
          AND column_name = 'verified_at' AND data_type = 'timestamp without time zone'
    ) THEN
        ALTER TABLE wallets ALTER COLUMN verified_at TYPE TIMESTAMPTZ USING verified_at AT TIME ZONE 'UTC';
    END IF;
    IF EXISTS (
        SELECT 1 FROM information_schema.columns
        WHERE table_schema = current_schema() AND table_name = 'wallets'
          AND column_name = 'created_at' AND data_type = 'timestamp without time zone'
    ) THEN
        ALTER TABLE wallets ALTER COLUMN created_at TYPE TIMESTAMPTZ USING created_at AT TIME ZONE 'UTC';
    END IF;
END $$;

-- Legacy addresses were registered without proof of ownership and historically on
-- mainnet, so they start as hedera-mainnet / PENDING_VERIFICATION and must re-verify.
UPDATE wallets
SET network = COALESCE(network, 'hedera-mainnet'),
    status = 'PENDING_VERIFICATION',
    version = COALESCE(version, 0),
    created_at = COALESCE(created_at, CURRENT_TIMESTAMP);

ALTER TABLE wallets ALTER COLUMN network SET NOT NULL;
ALTER TABLE wallets ALTER COLUMN status SET DEFAULT 'PENDING_VERIFICATION';
ALTER TABLE wallets ALTER COLUMN status SET NOT NULL;
ALTER TABLE wallets ALTER COLUMN version SET DEFAULT 0;
ALTER TABLE wallets ALTER COLUMN version SET NOT NULL;
ALTER TABLE wallets ALTER COLUMN created_at SET DEFAULT CURRENT_TIMESTAMP;
ALTER TABLE wallets ALTER COLUMN created_at SET NOT NULL;

ALTER TABLE wallets DROP CONSTRAINT IF EXISTS uk_wallets_address_network;
ALTER TABLE wallets ADD CONSTRAINT uk_wallets_address_network UNIQUE (wallet_address, network);

ALTER TABLE wallets DROP CONSTRAINT IF EXISTS chk_wallets_status;
ALTER TABLE wallets ADD CONSTRAINT chk_wallets_status
    CHECK (status IN ('PENDING_VERIFICATION', 'ACTIVE', 'REVOKED'));

ALTER TABLE wallets DROP CONSTRAINT IF EXISTS chk_wallets_active_verified;
ALTER TABLE wallets ADD CONSTRAINT chk_wallets_active_verified
    CHECK (status <> 'ACTIVE' OR verified_at IS NOT NULL);

CREATE INDEX IF NOT EXISTS idx_wallets_user_id ON wallets (user_id);

CREATE TABLE IF NOT EXISTS wallet_challenges (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    wallet_address VARCHAR(64) NOT NULL,
    network VARCHAR(40) NOT NULL,
    nonce VARCHAR(64) NOT NULL,
    message VARCHAR(2048) NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    consumed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_wallet_challenges_nonce UNIQUE (nonce),
    CONSTRAINT fk_wallet_challenges_user_id FOREIGN KEY (user_id) REFERENCES users (id)
);
CREATE INDEX IF NOT EXISTS idx_wallet_challenges_user_created ON wallet_challenges (user_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_wallet_challenges_expires_at ON wallet_challenges (expires_at);
