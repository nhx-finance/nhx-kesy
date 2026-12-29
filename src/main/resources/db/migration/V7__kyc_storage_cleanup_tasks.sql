CREATE TABLE kyc_storage_cleanup_tasks (
    id UUID PRIMARY KEY,
    object_key VARCHAR(512) NOT NULL,
    reason VARCHAR(64) NOT NULL,
    attempts INTEGER NOT NULL DEFAULT 0,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    last_error VARCHAR(255),
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT uk_kyc_storage_cleanup_object_key UNIQUE (object_key)
);
CREATE INDEX idx_kyc_storage_cleanup_due ON kyc_storage_cleanup_tasks (next_attempt_at);
