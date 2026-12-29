-- One-time forced re-login and OTP invalidation: legacy plaintext refresh tokens and OTPs are purged.
DELETE FROM refresh_tokens;
DELETE FROM otps;

ALTER TABLE refresh_tokens ALTER COLUMN token TYPE VARCHAR(128);
ALTER TABLE refresh_tokens ALTER COLUMN expiry_date TYPE TIMESTAMPTZ USING expiry_date AT TIME ZONE 'UTC';
ALTER TABLE refresh_tokens ALTER COLUMN created_at TYPE TIMESTAMPTZ USING created_at AT TIME ZONE 'UTC';
UPDATE refresh_tokens SET created_at = CURRENT_TIMESTAMP WHERE created_at IS NULL;
ALTER TABLE refresh_tokens ALTER COLUMN created_at SET NOT NULL;

ALTER TABLE refresh_tokens ADD COLUMN family_id UUID NOT NULL;
ALTER TABLE refresh_tokens ADD COLUMN used_at TIMESTAMPTZ;
ALTER TABLE refresh_tokens ADD COLUMN revoked_at TIMESTAMPTZ;
ALTER TABLE refresh_tokens ADD COLUMN replaced_by_hash VARCHAR(128);
CREATE INDEX idx_refresh_tokens_family_id ON refresh_tokens (family_id);

ALTER TABLE otps ALTER COLUMN otp_code TYPE VARCHAR(128);
ALTER TABLE otps ALTER COLUMN expiry_time TYPE TIMESTAMPTZ USING expiry_time AT TIME ZONE 'UTC';
ALTER TABLE otps ALTER COLUMN created_at TYPE TIMESTAMPTZ USING created_at AT TIME ZONE 'UTC';
UPDATE otps SET created_at = CURRENT_TIMESTAMP WHERE created_at IS NULL;
ALTER TABLE otps ALTER COLUMN created_at SET NOT NULL;

ALTER TABLE otps ADD COLUMN purpose VARCHAR(32) NOT NULL;
ALTER TABLE otps ADD COLUMN attempt_count INTEGER NOT NULL DEFAULT 0;
ALTER TABLE otps ADD COLUMN max_attempts INTEGER NOT NULL DEFAULT 5;
ALTER TABLE otps ADD COLUMN used_at TIMESTAMPTZ;

CREATE INDEX idx_otps_email_purpose_created ON otps (email, purpose, created_at);
CREATE UNIQUE INDEX uk_otps_active_purpose ON otps (email, purpose) WHERE used = false;

ALTER TABLE users ADD COLUMN token_version BIGINT NOT NULL DEFAULT 0;

CREATE TABLE revoked_access_tokens (
    jti VARCHAR(64) PRIMARY KEY,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL
);
CREATE INDEX idx_revoked_access_tokens_expires_at ON revoked_access_tokens (expires_at);
