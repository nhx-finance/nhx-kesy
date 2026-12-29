UPDATE users SET terms_accepted = FALSE WHERE terms_accepted IS NULL;
UPDATE users SET kyc_status = 'UNVERIFIED' WHERE kyc_status IS NULL;
UPDATE users SET role = 'INSTITUTIONAL_USER' WHERE role IS NULL;
UPDATE users SET created_at = COALESCE(updated_at, CURRENT_TIMESTAMP) WHERE created_at IS NULL;

ALTER TABLE users ALTER COLUMN terms_accepted SET DEFAULT FALSE;
ALTER TABLE users ALTER COLUMN terms_accepted SET NOT NULL;
ALTER TABLE users ALTER COLUMN kyc_status SET DEFAULT 'UNVERIFIED';
ALTER TABLE users ALTER COLUMN kyc_status SET NOT NULL;
ALTER TABLE users ALTER COLUMN role SET DEFAULT 'INSTITUTIONAL_USER';
ALTER TABLE users ALTER COLUMN role SET NOT NULL;
ALTER TABLE users ALTER COLUMN created_at SET NOT NULL;

ALTER TABLE users ALTER COLUMN verified_at TYPE TIMESTAMPTZ USING verified_at AT TIME ZONE 'UTC';
ALTER TABLE users ALTER COLUMN last_login_at TYPE TIMESTAMPTZ USING last_login_at AT TIME ZONE 'UTC';
ALTER TABLE users ALTER COLUMN created_at TYPE TIMESTAMPTZ USING created_at AT TIME ZONE 'UTC';
ALTER TABLE users ALTER COLUMN updated_at TYPE TIMESTAMPTZ USING updated_at AT TIME ZONE 'UTC';

UPDATE newsletter_subscribers SET subscribed_at = CURRENT_TIMESTAMP WHERE subscribed_at IS NULL;
ALTER TABLE newsletter_subscribers ALTER COLUMN subscribed_at TYPE TIMESTAMPTZ USING subscribed_at AT TIME ZONE 'UTC';
ALTER TABLE newsletter_subscribers ALTER COLUMN subscribed_at SET NOT NULL;

CREATE TABLE notification_outbox (
    id UUID PRIMARY KEY,
    event_type VARCHAR(64) NOT NULL,
    recipient_email VARCHAR(320) NOT NULL,
    payload_json TEXT NOT NULL,
    sensitive_data TEXT,
    dedupe_key VARCHAR(160) NOT NULL,
    status VARCHAR(20) NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    max_attempts INTEGER NOT NULL DEFAULT 8,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    locked_at TIMESTAMPTZ,
    last_error VARCHAR(500),
    created_at TIMESTAMPTZ NOT NULL,
    sent_at TIMESTAMPTZ,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uk_outbox_event_dedupe UNIQUE (event_type, dedupe_key),
    CONSTRAINT chk_outbox_status CHECK (status IN ('PENDING', 'PROCESSING', 'SENT', 'DEAD')),
    CONSTRAINT chk_outbox_attempts CHECK (attempts >= 0 AND max_attempts > 0)
);
CREATE INDEX idx_outbox_due ON notification_outbox (status, next_attempt_at);
