CREATE TABLE kyc_cases (
    id UUID PRIMARY KEY,
    user_id UUID NOT NULL,
    status VARCHAR(40) NOT NULL DEFAULT 'UNVERIFIED',
    current_document_id UUID,
    assigned_reviewer_id UUID,
    reviewer_id UUID,
    reviewed_at TIMESTAMPTZ,
    initiated_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    version BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT uk_kyc_cases_user_id UNIQUE (user_id),
    CONSTRAINT fk_kyc_cases_user_id FOREIGN KEY (user_id) REFERENCES users (id)
);

CREATE INDEX idx_kyc_cases_status_updated_at ON kyc_cases (status, updated_at);

INSERT INTO kyc_cases (
    id, user_id, status, current_document_id, initiated_at, created_at, updated_at, version
)
SELECT
    gen_random_uuid(),
    u.id,
    CASE
        WHEN u.kyc_status IN ('UNVERIFIED', 'PENDING', 'INITIATED', 'SUBMITTED', 'VERIFIED', 'REJECTED', 'RESUBMISSIONREQUIRED')
            THEN u.kyc_status
        ELSE 'UNVERIFIED'
    END,
    latest.id,
    COALESCE(latest.submitted_at AT TIME ZONE 'UTC', u.created_at, CURRENT_TIMESTAMP),
    COALESCE(u.created_at, CURRENT_TIMESTAMP),
    COALESCE(u.updated_at, u.created_at, CURRENT_TIMESTAMP),
    0
FROM users u
LEFT JOIN LATERAL (
    SELECT d.id, d.submitted_at
    FROM kyc_documents d
    WHERE d.user_id = u.id
    ORDER BY d.submitted_at DESC NULLS LAST, d.id DESC
    LIMIT 1
) latest ON TRUE
WHERE (u.kyc_status IS NOT NULL AND u.kyc_status <> 'UNVERIFIED')
   OR latest.id IS NOT NULL
ON CONFLICT (user_id) DO NOTHING;

ALTER TABLE kyc_documents ADD COLUMN kyc_case_id UUID;
ALTER TABLE kyc_documents ADD COLUMN submission_number INTEGER;
ALTER TABLE kyc_documents ADD COLUMN status VARCHAR(40);
ALTER TABLE kyc_documents ADD COLUMN is_current BOOLEAN;
ALTER TABLE kyc_documents ADD COLUMN reviewer_id UUID;
ALTER TABLE kyc_documents ADD COLUMN reviewed_at TIMESTAMPTZ;
ALTER TABLE kyc_documents ADD COLUMN customer_message VARCHAR(2000);
ALTER TABLE kyc_documents ADD COLUMN internal_notes VARCHAR(4000);
ALTER TABLE kyc_documents ADD COLUMN version BIGINT DEFAULT 0;
ALTER TABLE kyc_documents ADD COLUMN document_front_content_type VARCHAR(64);
ALTER TABLE kyc_documents ADD COLUMN document_back_content_type VARCHAR(64);
ALTER TABLE kyc_documents ADD COLUMN document_front_sha256 VARCHAR(64);
ALTER TABLE kyc_documents ADD COLUMN document_back_sha256 VARCHAR(64);
ALTER TABLE kyc_documents ADD COLUMN document_front_size BIGINT;
ALTER TABLE kyc_documents ADD COLUMN document_back_size BIGINT;

UPDATE kyc_documents d
SET kyc_case_id = c.id
FROM kyc_cases c
WHERE c.user_id = d.user_id AND d.kyc_case_id IS NULL;

UPDATE kyc_documents d
SET is_current = (d.id = c.current_document_id)
FROM kyc_cases c
WHERE c.id = d.kyc_case_id;

UPDATE kyc_documents d
SET status = CASE WHEN d.is_current THEN c.status ELSE 'SUPERSEDED' END
FROM kyc_cases c
WHERE c.id = d.kyc_case_id;

WITH numbered AS (
    SELECT id, ROW_NUMBER() OVER (
        PARTITION BY kyc_case_id ORDER BY submitted_at ASC NULLS FIRST, id ASC
    ) AS rn
    FROM kyc_documents
)
UPDATE kyc_documents d
SET submission_number = numbered.rn
FROM numbered
WHERE numbered.id = d.id;

UPDATE kyc_documents SET version = 0 WHERE version IS NULL;

ALTER TABLE kyc_documents ALTER COLUMN kyc_case_id SET NOT NULL;
ALTER TABLE kyc_documents ALTER COLUMN submission_number SET NOT NULL;
ALTER TABLE kyc_documents ALTER COLUMN status SET NOT NULL;
ALTER TABLE kyc_documents ALTER COLUMN is_current SET NOT NULL;
ALTER TABLE kyc_documents ALTER COLUMN version SET NOT NULL;
ALTER TABLE kyc_documents ALTER COLUMN version SET DEFAULT 0;

ALTER TABLE kyc_documents
    ADD CONSTRAINT fk_kyc_documents_kyc_case FOREIGN KEY (kyc_case_id) REFERENCES kyc_cases (id),
    ADD CONSTRAINT uk_kyc_documents_case_submission UNIQUE (kyc_case_id, submission_number);

CREATE INDEX idx_kyc_documents_case_current ON kyc_documents (kyc_case_id, is_current);
CREATE UNIQUE INDEX uk_kyc_documents_one_current ON kyc_documents (kyc_case_id) WHERE is_current = TRUE;

CREATE TABLE kyc_audit_events (
    id UUID PRIMARY KEY,
    kyc_case_id UUID NOT NULL,
    kyc_document_id UUID,
    actor_user_id UUID,
    action VARCHAR(64) NOT NULL,
    from_status VARCHAR(40),
    to_status VARCHAR(40),
    reason VARCHAR(500),
    trace_id VARCHAR(64),
    created_at TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_kyc_audit_events_case_created ON kyc_audit_events (kyc_case_id, created_at);

CREATE FUNCTION prevent_kyc_audit_modification() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION 'kyc_audit_events is append-only';
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_kyc_audit_events_immutable
    BEFORE UPDATE OR DELETE ON kyc_audit_events
    FOR EACH ROW EXECUTE FUNCTION prevent_kyc_audit_modification();

UPDATE kyc_documents SET submitted_at = CURRENT_TIMESTAMP WHERE submitted_at IS NULL;
ALTER TABLE kyc_documents ALTER COLUMN submitted_at TYPE TIMESTAMPTZ USING submitted_at AT TIME ZONE 'UTC';
ALTER TABLE kyc_documents ALTER COLUMN submitted_at SET NOT NULL;
