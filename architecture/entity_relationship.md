# Physical Entity Relationship and Schema Reference

Schema is owned by Flyway migrations `V1` through `V7` in `src/main/resources/db/migration/` and validated by Hibernate (`spring.jpa.hibernate.ddl-auto: validate`). All column names below are physical snake_case PostgreSQL identifiers. Every `java.time.Instant` column is ultimately `TIMESTAMPTZ` (`V1` used `TIMESTAMP` for some tables and `V2`–`V6` converted those columns to `TIMESTAMPTZ USING ... AT TIME ZONE 'UTC'`; `V2` and `V5`–`V7` also declare new timestamp columns directly as `TIMESTAMPTZ`). Calendar dates use `DATE`, KES amounts use `NUMERIC(19,2)`, and token amounts use `NUMERIC(19,8)`.

There are **15 application tables** plus Flyway's own `flyway_schema_history` bookkeeping table.

## ER diagram (database-enforced relationships)

Mermaid entity types omit precision parentheses for diagram parser compatibility; exact lengths and precisions are in the tables below. Only database foreign keys (`FOREIGN KEY ... REFERENCES`) are drawn as connecting relationships.

```mermaid
erDiagram
    users ||--o{ wallets : "fk_wallets_user_id"
    users ||--o{ wallet_challenges : "fk_wallet_challenges_user_id"
    users ||--o{ refresh_tokens : "fk_refresh_tokens_user_id"
    users ||--o{ kyc_documents : "fk_kyc_documents_user_id"
    users ||--|| kyc_cases : "fk_kyc_cases_user_id"
    users ||--o{ mints : "fk_mints_user_id"
    wallets ||--o{ mints : "fk_mints_wallet_id"
    kyc_cases ||--o{ kyc_documents : "fk_kyc_documents_kyc_case"
    mints ||--o{ mint_audit_events : "fk_mint_audit_mint"
    mints ||--o{ mint_execution_attempts : "fk_mint_attempt_mint"

    users {
        UUID id PK
        VARCHAR email UK "uk_users_email"
        VARCHAR password_hash
        DATE dob
        VARCHAR kyc_status
        VARCHAR role
        BOOLEAN email_verified
        BOOLEAN enabled
        BIGINT token_version
        TIMESTAMPTZ created_at
    }
    wallets {
        UUID id PK
        UUID user_id FK
        VARCHAR wallet_address
        VARCHAR network
        VARCHAR status
        TIMESTAMPTZ verified_at
        BIGINT version
    }
    wallet_challenges {
        UUID id PK
        UUID user_id FK
        VARCHAR wallet_address
        VARCHAR network
        VARCHAR nonce UK "uk_wallet_challenges_nonce"
        VARCHAR message
        TIMESTAMPTZ expires_at
        TIMESTAMPTZ consumed_at
    }
    refresh_tokens {
        UUID id PK
        UUID user_id FK
        VARCHAR token UK "stores SHA-256 hash"
        UUID family_id
        TIMESTAMPTZ expiry_date
        TIMESTAMPTZ used_at
        TIMESTAMPTZ revoked_at
    }
    kyc_cases {
        UUID id PK
        UUID user_id UK "fk_kyc_cases_user_id"
        VARCHAR status
        UUID current_document_id "logical pointer, no DB FK"
        BIGINT version
    }
    kyc_documents {
        UUID id PK
        UUID user_id FK
        UUID kyc_case_id FK
        INTEGER submission_number
        VARCHAR document_number
        VARCHAR status
        BOOLEAN is_current
        TIMESTAMPTZ submitted_at
        BIGINT version
    }
    mints {
        UUID id PK
        UUID user_id FK
        UUID wallet_id FK
        NUMERIC amount_kes
        NUMERIC tokens_amount
        NUMERIC tokens_minted
        VARCHAR status
        VARCHAR payment_reference
        VARCHAR provider_receipt
        BIGINT version
    }
    mint_audit_events {
        UUID id PK
        UUID mint_id FK
        VARCHAR event_type
        VARCHAR from_status
        VARCHAR to_status
        UUID actor_id "no DB FK"
        UUID attempt_id "no DB FK"
        TIMESTAMPTZ created_at
    }
    mint_execution_attempts {
        UUID id PK
        UUID mint_id FK
        VARCHAR step
        VARCHAR idempotency_key UK
        VARCHAR status
        INTEGER attempt_count
        BIGINT version
    }
    kyc_storage_cleanup_tasks {
        UUID id PK
        VARCHAR object_key UK "uk_kyc_storage_cleanup_object_key"
        VARCHAR reason
        INTEGER attempts
        TIMESTAMPTZ next_attempt_at
        VARCHAR last_error
        TIMESTAMPTZ created_at
    }
    otps {
        UUID id PK
        VARCHAR email
        VARCHAR otp_code "HMAC-SHA256 hash"
        VARCHAR purpose
        TIMESTAMPTZ expiry_time
        BOOLEAN used
    }
    revoked_access_tokens {
        VARCHAR jti PK
        TIMESTAMPTZ expires_at
        TIMESTAMPTZ created_at
    }
    notification_outbox {
        UUID id PK
        VARCHAR event_type
        VARCHAR recipient_email
        VARCHAR dedupe_key
        VARCHAR status
        INTEGER attempts
        TIMESTAMPTZ next_attempt_at
        BIGINT version
    }
    newsletter_subscribers {
        BIGINT id PK
        VARCHAR email UK
        TIMESTAMPTZ subscribed_at
    }
    kyc_audit_events {
        UUID id PK
        UUID kyc_case_id "logical UUID, no DB FK"
        UUID kyc_document_id "no DB FK"
        UUID actor_user_id "no DB FK"
        VARCHAR action
        TIMESTAMPTZ created_at
    }
```

## Tables with no database foreign keys

These tables are real entities but have **no `FOREIGN KEY` constraints** to other tables — keep that in mind for joins, orphan cleanup, and ER interpretation:

- `kyc_audit_events`: `kyc_case_id`, `kyc_document_id`, and `actor_user_id` are plain `UUID` columns without DB foreign keys (logical references to `kyc_cases.id`, `kyc_documents.id`, and `users.id` respectively). Entity `KycAuditEvent` stores UUID fields directly.
- `otps`: keyed by `email` string (normalized lowercase) rather than `user_id`; there is no FK to `users`, so OTP rows are not auto-deleted when a user row is deleted.
- `notification_outbox`: stores `recipient_email` and event-specific JSON in `payload_json`; no FK to `users` or `mints`.
- `newsletter_subscribers`: standalone (`email` only).
- `revoked_access_tokens`: keyed by JWT `jti` (`VARCHAR(64)` PK), no FK to `users`.
- `kyc_storage_cleanup_tasks` (V7): `object_key` is a plain `VARCHAR(512)` string (unique per task), not an FK to `kyc_documents`. Tasks are intentionally self-contained so cleanup records survive independent of document/case rows and are never cascade-deleted from business tables.

In addition, within tables that **do** have foreign keys, several UUID reference columns intentionally have **no** database FK constraint:

| Table | Column(s) without DB FK | Meaning |
|---|---|---|
| `kyc_cases` | `current_document_id`, `assigned_reviewer_id`, `reviewer_id` | `current_document_id` points logically to a `kyc_documents.id` in the same case (avoids circular DDL dependency with `kyc_documents.kyc_case_id`); reviewer columns hold user UUIDs without FK. |
| `kyc_documents` | `reviewer_id` | Reviewer user UUID without FK. |
| `mints` | `payment_confirmed_by`, `approver_id`, `executor_id`, `reconciled_by` | Actor/admin UUIDs stored for audit attribution without FK to `users` (system/webhook payment confirmations leave `payment_confirmed_by` null). |
| `mint_audit_events` | `actor_id`, `attempt_id` | Actor UUID and `mint_execution_attempts.id` reference without FK. |
| `refresh_tokens` | `family_id`, `replaced_by_hash` | `family_id` groups tokens of one login family (indexed, not FK); `replaced_by_hash` is the new token hash string. |

## Column reference by table

Notation: `NN` = `NOT NULL`; defaults listed are the PostgreSQL defaults set by migrations (JPA may also initialize values in Java). Constraints in backticks are named database constraints.

### `users`

| Column | Physical type | Nullability / default | Constraints |
|---|---|---|---|
| `id` | `UUID` | NN, PK (generated in Java) | PK |
| `email` | `VARCHAR(255)` | NN | `uk_users_email` UNIQUE |
| `password_hash` | `VARCHAR(255)` | NN | BCrypt hash |
| `first_name`, `last_name` | `VARCHAR(255)` | nullable | |
| `dob` | `DATE` | nullable | Java `LocalDate` |
| `country`, `province`, `timezone`, `mpesa_number` | `VARCHAR(255)` | nullable | |
| `terms_accepted` | `BOOLEAN` | NN, default `false` | set NN in V2 |
| `terms_version` | `VARCHAR(255)` | nullable | |
| `kyc_status` | `VARCHAR(40)` | NN, default `'UNVERIFIED'` | `KycStatus` string projection |
| `role` | `VARCHAR(40)` | NN, default `'INSTITUTIONAL_USER'` | `UserRole` string |
| `email_verified` | `BOOLEAN` | NN, default `false` | |
| `enabled` | `BOOLEAN` | NN, default `false` | set true on OTP verification |
| `token_version` | `BIGINT` | NN, default `0` (V3) | compared with JWT `ver` |
| `verified_at`, `last_login_at` | `TIMESTAMPTZ` | nullable | converted to TIMESTAMPTZ in V2 |
| `created_at` | `TIMESTAMPTZ` | NN (set NN in V2 after backfill) | |
| `updated_at` | `TIMESTAMPTZ` | nullable | |

### `wallets`

| Column | Physical type | Nullability / default | Constraints |
|---|---|---|---|
| `id` | `UUID` | NN, PK | PK |
| `user_id` | `UUID` | NN | FK `fk_wallets_user_id` -> `users(id)` |
| `wallet_address` | `VARCHAR(64)` | NN (altered from 255 in V4) | canonical `shard.realm.num` |
| `network` | `VARCHAR(40)` | NN (V4, backfilled `'hedera-mainnet'` on existing rows) | `hedera-mainnet` / `hedera-testnet` |
| `public_key` | `VARCHAR(256)` | nullable | DER string from Hedera `PublicKey.toStringDER()` |
| `key_type` | `VARCHAR(16)` | nullable | `ED25519` or `ECDSA` |
| `status` | `VARCHAR(32)` | NN, default `'PENDING_VERIFICATION'` | check `chk_wallets_status IN ('PENDING_VERIFICATION','ACTIVE','REVOKED')` |
| `verified_at` | `TIMESTAMPTZ` | nullable | |
| `version` | `BIGINT` | NN, default `0` | JPA `@Version` |
| `created_at` | `TIMESTAMPTZ` | NN, default `CURRENT_TIMESTAMP` | |

- Unique constraint `uk_wallets_address_network (wallet_address, network)` (V4 dropped the old single-column `wallet_address` unique constraint).
- Check constraint `chk_wallets_active_verified`: `status <> 'ACTIVE' OR verified_at IS NOT NULL`.
- Index `idx_wallets_user_id (user_id)`.
- `Wallet.isVerified()` is computed in Java as `status == WalletStatus.ACTIVE && verifiedAt != null` (not a DB column).

### `wallet_challenges` (created in V4)

- `id UUID PRIMARY KEY`, `user_id UUID NOT NULL` FK `fk_wallet_challenges_user_id` -> `users(id)`, `wallet_address VARCHAR(64) NOT NULL`, `network VARCHAR(40) NOT NULL`, `nonce VARCHAR(64) NOT NULL` with `CONSTRAINT uk_wallet_challenges_nonce UNIQUE (nonce)`, `message VARCHAR(2048) NOT NULL`, `expires_at TIMESTAMPTZ NOT NULL`, `consumed_at TIMESTAMPTZ` (null until verified), `created_at TIMESTAMPTZ NOT NULL`.
- Indexes: `idx_wallet_challenges_user_created (user_id, created_at DESC)`, `idx_wallet_challenges_expires_at (expires_at)`. No `version` column on `WalletChallenge` entity/table (uses row pessimistic lock and `consumed_at` check).

### `refresh_tokens` (V1 altered by V3)

| Column | Physical type | Nullability / default | Notes |
|---|---|---|---|
| `id` | `UUID` | NN, PK | |
| `user_id` | `UUID` | NN | FK `fk_refresh_tokens_user_id` -> `users(id)` |
| `token` | `VARCHAR(128)` | NN | Stores SHA-256 hex hash; unique `uk_refresh_tokens_token` |
| `expiry_date` | `TIMESTAMPTZ` | NN | converted from TIMESTAMP in V3 |
| `created_at` | `TIMESTAMPTZ` | NN | backfilled and set NN in V3 |
| `family_id` | `UUID` | NN (added V3 after table purge) | rotation family; index `idx_refresh_tokens_family_id (family_id)` |
| `used_at` | `TIMESTAMPTZ` | nullable | rotation timestamp |
| `revoked_at` | `TIMESTAMPTZ` | nullable | revocation timestamp |
| `replaced_by_hash` | `VARCHAR(128)` | nullable | hash of replacement refresh token |

- Index `idx_refresh_tokens_user_id (user_id)` (V1). `RefreshToken` has no `@Version` column; updates use `PESSIMISTIC_WRITE` row lock.

### `otps` (V1 altered by V3)

| Column | Physical type | Nullability / default | Notes |
|---|---|---|---|
| `id` | `UUID` | NN, PK | |
| `email` | `VARCHAR(255)` | NN | normalized lowercase |
| `otp_code` | `VARCHAR(128)` | NN | HMAC-SHA256 hex digest (64 hex chars stored in 128-col) |
| `purpose` | `VARCHAR(32)` | NN (added V3) | `EMAIL_VERIFICATION` or `PASSWORD_RESET` |
| `expiry_time` | `TIMESTAMPTZ` | NN | converted in V3 |
| `used` | `BOOLEAN` | NN, default `false` | |
| `attempt_count` | `INTEGER` | NN, default `0` (V3) | |
| `max_attempts` | `INTEGER` | NN, default `5` (V3) | |
| `created_at` | `TIMESTAMPTZ` | NN | backfilled/set NN in V3 |
| `used_at` | `TIMESTAMPTZ` | nullable | |

- Partial unique index `uk_otps_active_purpose ON otps (email, purpose) WHERE used = false`.
- Indexes `idx_otps_email (email)` and `idx_otps_email_purpose_created (email, purpose, created_at)`.
- No FK to `users`. No `version` column.

### `revoked_access_tokens` (created in V3)

- `jti VARCHAR(64) PRIMARY KEY`, `expires_at TIMESTAMPTZ NOT NULL`, `created_at TIMESTAMPTZ NOT NULL`.
- Index `idx_revoked_access_tokens_expires_at (expires_at)` (used by `RevokedAccessTokenCleaner` purge).

### `kyc_cases` (created in V6)

- `id UUID PRIMARY KEY`, `user_id UUID NOT NULL` with `CONSTRAINT uk_kyc_cases_user_id UNIQUE (user_id)` and FK `fk_kyc_cases_user_id REFERENCES users(id)` (enforces one case per user — logical 1:1 `users` to `kyc_cases`).
- `status VARCHAR(40) NOT NULL DEFAULT 'UNVERIFIED'` (no DB CHECK constraint on KYC statuses — allowed values enforced in Java `KycStatus`: `UNVERIFIED`, `PENDING`, `INITIATED`, `SUBMITTED`, `VERIFIED`, `REJECTED`, `RESUBMISSIONREQUIRED`; `SUPERSEDED` belongs to superseded documents).
- `current_document_id UUID` (nullable, **no DB FK**), `assigned_reviewer_id UUID`, `reviewer_id UUID`, `reviewed_at TIMESTAMPTZ`, `initiated_at TIMESTAMPTZ`.
- `created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP`, `updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP`, `version BIGINT NOT NULL DEFAULT 0` (JPA `@Version`).
- Index `idx_kyc_cases_status_updated_at (status, updated_at)`.

### `kyc_documents` (V1 table extended in V6)

| Column | Physical type | Nullability / default | Notes |
|---|---|---|---|
| `id` | `UUID` | NN, PK | document/submission attempt ID |
| `user_id` | `UUID` | NN | FK `fk_kyc_documents_user_id` -> `users(id)` |
| `kyc_case_id` | `UUID` | NN (V6) | FK `fk_kyc_documents_kyc_case` -> `kyc_cases(id)` |
| `full_name` | `VARCHAR(255)` | NN | applicant name at submission time |
| `dob` | `VARCHAR(255)` | NN | **string** ISO `LocalDate.toString()` (`yyyy-MM-dd`), unlike `users.dob DATE` |
| `document_type` | `VARCHAR(255)` | NN | canonical `NATIONAL_ID`, `PASSPORT`, `DRIVERS_LICENSE` |
| `document_number` | `VARCHAR(255)` | NN | **plaintext** — no column encryption |
| `document_front_path`, `document_back_path` | `VARCHAR(255)` | nullable (front set in app) | object keys, not absolute filesystem paths |
| `document_front_content_type`, `document_back_content_type` | `VARCHAR(64)` | nullable (V6) | canonical MIME |
| `document_front_sha256`, `document_back_sha256` | `VARCHAR(64)` | nullable (V6) | SHA-256 hex |
| `document_front_size`, `document_back_size` | `BIGINT` | nullable (V6) | byte counts |
| `submission_number` | `INTEGER` | NN (V6) | 1-based sequence within case |
| `status` | `VARCHAR(40)` | NN (V6) | document-level `KycStatus` including `SUPERSEDED` |
| `is_current` | `BOOLEAN` | NN (V6) | true for the active submission of the case |
| `reviewer_id` | `UUID` | nullable (V6) | no DB FK |
| `reviewed_at` | `TIMESTAMPTZ` | nullable (V6) | |
| `customer_message` | `VARCHAR(2000)` | nullable (V6) | customer-safe reason |
| `internal_notes` | `VARCHAR(4000)` | nullable (V6) | never emailed |
| `version` | `BIGINT` | NN, default `0` (V6) | JPA `@Version` |
| `submitted_at` | `TIMESTAMPTZ` | NN (converted to TIMESTAMPTZ and set NN in V6) | |

- **V6 backfill document status rule:** V6 sets each row's `status` using `CASE WHEN d.is_current THEN c.status ELSE 'SUPERSEDED' END` — a current document takes the **exact case status** (a legacy `UNVERIFIED` case backfilled with a current document gets document `status = 'UNVERIFIED'`, never a synthesized `'SUBMITTED'`), and non-current documents become `SUPERSEDED`. Application-created submissions in `KycSubmissionPersistence` explicitly build new rows with `status = SUBMITTED`.
- Unique constraint `uk_kyc_documents_case_submission (kyc_case_id, submission_number)`.
- Partial unique index `uk_kyc_documents_one_current ON kyc_documents (kyc_case_id) WHERE is_current = TRUE` — enforces at most one current submission per case.
- Indexes `idx_kyc_documents_user_id (user_id)`, `idx_kyc_documents_case_current (kyc_case_id, is_current)`.

### `kyc_audit_events` (created in V6)

- `id UUID PRIMARY KEY`, `kyc_case_id UUID NOT NULL`, `kyc_document_id UUID`, `actor_user_id UUID` — **none of these three UUID columns has a DB foreign key constraint**.
- `action VARCHAR(64) NOT NULL` (values written by `KycAuditSupport` callers: `CASE_INITIATED`, `SUBMISSION_CREATED`, `STATUS_CHANGED`, `DOCUMENT_DOWNLOADED`, `DOWNLOAD_URL_ISSUED`), `from_status VARCHAR(40)`, `to_status VARCHAR(40)`, `reason VARCHAR(500)` (truncated to 500 chars), `trace_id VARCHAR(64)`, `created_at TIMESTAMPTZ NOT NULL`.
- Index `idx_kyc_audit_events_case_created (kyc_case_id, created_at)`.
- Trigger `trg_kyc_audit_events_immutable`: `BEFORE UPDATE OR DELETE ... FOR EACH ROW EXECUTE FUNCTION prevent_kyc_audit_modification()` which raises exception `'kyc_audit_events is append-only'`. Entity is not annotated `@Version` (implements `Persistable<UUID>` with preassigned ID); repository exposes only `save` and `findByKycCaseIdOrderByCreatedAtAsc`.

### `kyc_storage_cleanup_tasks` (created in V7)

Created by `V7__kyc_storage_cleanup_tasks.sql`; entity `KycStorageCleanupTask` (`src/main/java/com/javaguy/nhx/model/entity/KycStorageCleanupTask.java`), repository `KycStorageCleanupTaskRepository` extending `JpaRepository<KycStorageCleanupTask, UUID>`.

| Column | Physical type | Nullability / default | Constraints / notes |
|---|---|---|---|
| `id` | `UUID` | NN, PK | `@GeneratedValue(strategy = GenerationType.UUID)` |
| `object_key` | `VARCHAR(512)` | NN | `CONSTRAINT uk_kyc_storage_cleanup_object_key UNIQUE (object_key)` — dedupes retry tasks per storage object key |
| `reason` | `VARCHAR(64)` | NN | Service truncates reason to 64 chars (caller passes `COMPENSATION_DELETE_FAILED`); service fallback reason when null is `CLEANUP_REQUIRED` |
| `attempts` | `INTEGER` | NN, default `0` | incremented on each failed retry |
| `next_attempt_at` | `TIMESTAMPTZ` | NN | set to `now + 30s` on initial `recordFailedDeletes`; updated with backoff on failure |
| `last_error` | `VARCHAR(255)` | nullable | sanitized exception class simple name (`e.getClass().getSimpleName()`) |
| `created_at` | `TIMESTAMPTZ` | NN | set from `Clock` |

- Index `idx_kyc_storage_cleanup_due (next_attempt_at)` supports due-task selection (`findDue`: `where t.nextAttemptAt <= :now order by t.nextAttemptAt asc`, `PageRequest.of(0, 50)`).
- No `version` column (entity has no `@Version`) and **no foreign key constraints**.
- Repository methods used: `findByObjectKey(String)` (dedupe check in `recordFailedDeletes`), `findDue(Instant, Pageable)` (read inside short `TransactionTemplate`), `save` (insert), `deleteById` (remove task in short TX after successful object delete), and standard JPA `findById` (in failure update branch). No native `FOR UPDATE SKIP LOCKED` locking is used by `findDue` — object deletion itself is idempotent (`deleteIfExists` locally / `deleteIfExists` on blob) and duplicate concurrent processing is tolerated. Claimed rows get a 60s `nextAttemptAt` lease updated inside the claim transaction to reduce duplicate concurrent picks.

### `mints` (V1 extended by V5)

| Column | Physical type | Nullability / default | Notes |
|---|---|---|---|
| `id` | `UUID` | NN, PK | `requestId` in API DTOs |
| `user_id` | `UUID` | NN | FK `fk_mints_user_id` -> `users(id)` |
| `wallet_id` | `UUID` | NN | FK `fk_mints_wallet_id` -> `wallets(id)` |
| `amount_kes` | `NUMERIC(19,2)` | NN | check `chk_mints_amount_kes_positive (amount_kes > 0)` |
| `tokens_amount` | `NUMERIC(19,8)` | NN (V5 backfilled then `SET NOT NULL`) | check `chk_mints_tokens_amount_nonneg (tokens_amount >= 0)` |
| `tokens_minted` | `NUMERIC(19,8)` | nullable | check `chk_mints_tokens_minted_nonneg (tokens_minted IS NULL OR tokens_minted >= 0)`; response DTO maps null to `0` |
| `status` | `VARCHAR(40)` | NN | check `chk_mints_status` IN 11 `MintStatus` values (listed below) |
| `date_initiated` | `DATE` | NN | `LocalDate` set from `LocalDate.now(clock)` |
| `restriction_end_date` | `DATE` | nullable | set on completion to `LocalDate.now(clock) + 45 days` |
| `payment_reference` | `VARCHAR(255)` | nullable | partial unique `uk_mints_payment_reference ... WHERE payment_reference IS NOT NULL` |
| `payment_provider` | `VARCHAR(40)` | nullable (V5) | `"MANUAL_VERIFIED"` for admin or `"MPESA"` for webhook |
| `provider_receipt` | `VARCHAR(100)` | nullable (V5) | partial unique `uk_mints_provider_receipt ... WHERE provider_receipt IS NOT NULL` |
| `paid_amount_kes` | `NUMERIC(19,2)` | nullable (V5) | recorded even on mismatch (stored for reconciliation) |
| `paid_at` | `TIMESTAMPTZ` | nullable (V5) | |
| `payment_expires_at` | `TIMESTAMPTZ` | nullable (V5) | `created + paymentWindow` on new requests |
| `payment_confirmed_by` | `UUID` | nullable (V5) | admin UUID for manual confirmation; null for webhook; no FK |
| `treasury_transaction_id` | `VARCHAR(255)` | nullable | legacy column kept in schema/DTOs; never set on new requests |
| `unsigned_transaction_id` | `VARCHAR(255)` | nullable | created in V1 as VARCHAR(255); V5 `ADD COLUMN IF NOT EXISTS ... VARCHAR(128)` is a no-op on V1-created DBs so physical type stays VARCHAR(255) |
| `approver_id` | `UUID` | nullable (V5) | no FK |
| `approved_at` | `TIMESTAMPTZ` | nullable (V5) | |
| `executor_id` | `UUID` | nullable (V5) | set on MINT leg claim; no FK |
| `execution_started_at` | `TIMESTAMPTZ` | nullable (V5) | set on first leg claim if null |
| `completed_at` | `TIMESTAMPTZ` | nullable (V5) | |
| `mint_transaction_id` | `VARCHAR(128)` | nullable (V5) | real chain tx ID from confirmation |
| `transfer_transaction_id` | `VARCHAR(128)` | nullable (V5) | real chain tx ID from confirmation |
| `failure_reason` | `VARCHAR(500)` | nullable (V5) | |
| `rejection_reason` | `VARCHAR(500)` | nullable (V5) | customer-safe |
| `status_before_reconciliation` | `VARCHAR(40)` | nullable (V5) | |
| `client_idempotency_key` | `VARCHAR(128)` | nullable (V5) | partial unique `uk_mints_user_client_idempotency (user_id, client_idempotency_key) WHERE client_idempotency_key IS NOT NULL` |
| `client_request_hash` | `VARCHAR(64)` | nullable (V5) | SHA-256 of `amountKesPlain\|walletId` |
| `reconciled_by` | `UUID` | nullable (V5) | no FK |
| `reconciled_at` | `TIMESTAMPTZ` | nullable (V5) | |
| `version` | `BIGINT` | NN, default `0` (V5) | JPA `@Version` |
| `created_at` | `TIMESTAMPTZ` | NN (converted from V1 TIMESTAMP in V5 after null backfill) | |
| `updated_at` | `TIMESTAMPTZ` | nullable (V5) | |

- Check `chk_mints_status` allows exactly: `'REQUESTED'`, `'PAYMENT_PENDING'`, `'PAYMENT_CONFIRMED'`, `'APPROVED'`, `'MINT_SUBMITTED'`, `'MINT_CONFIRMED'`, `'TRANSFER_SUBMITTED'`, `'COMPLETED'`, `'REJECTED'`, `'FAILED'`, `'RECONCILIATION_REQUIRED'`.
- Indexes: `idx_mints_user_id (user_id)` (V1), `idx_mints_status (status)` (V1, still present alongside V5 index), `idx_mints_status_created_at (status, created_at DESC)` (V5), `idx_mints_payment_expires_at (payment_expires_at)` (V5).
- V5 legacy status mapping (historical DB strings only, not current enum values): `'PENDING'` and `'CONFIRMED'` -> `'PAYMENT_PENDING'`, `'MINTED'` -> `'MINT_CONFIRMED'`, `'TRANSFERRED'` -> `'COMPLETED'`; other unmapped values -> `'FAILED'` with `failure_reason='LEGACY_UNMAPPED_STATUS'`.

### `mint_audit_events` (created in V5)

- `id UUID PRIMARY KEY`, `mint_id UUID NOT NULL` with FK `fk_mint_audit_mint REFERENCES mints(id)` (only audit table with an FK).
- `from_status VARCHAR(40)` (nullable — null on `CREATED` row), `to_status VARCHAR(40) NOT NULL`, `event_type VARCHAR(64) NOT NULL` (e.g. `CREATED`, `PAYMENT_WINDOW_STARTED`, `PAYMENT_CONFIRMED`, `MINT_APPROVED`, `MINT_REJECTED`, `MINT_SUBMITTED`, `EXECUTION_OUTCOME_UNKNOWN`, `MINT_CONFIRMED`, `MINT_COMPLETED`, `MINT_RECONCILED`, etc.), `actor_id UUID` (no FK, null for system events), `actor_type VARCHAR(24) NOT NULL` (`USER`, `ADMIN`, `PAYMENT_PROVIDER`, `SYSTEM`), `attempt_id UUID` (no FK), `reason VARCHAR(1000)` (truncated to 1000 chars), `metadata_json TEXT` (JSON string), `trace_id VARCHAR(64)`, `created_at TIMESTAMPTZ NOT NULL`.
- Index `idx_mint_audit_mint_created (mint_id, created_at ASC)`.
- Trigger `trg_mint_audit_immutable`: `BEFORE UPDATE OR DELETE` executing `prevent_mint_audit_mutation()`, raising `'mint_audit_events is append-only'`. Entity has `@Immutable`; repository exposes only `save` and query methods.

### `mint_execution_attempts` (created in V5)

| Column | Physical type | Nullability / default | Constraints |
|---|---|---|---|
| `id` | `UUID` | NN, PK | |
| `mint_id` | `UUID` | NN | FK `fk_mint_attempt_mint` -> `mints(id)` |
| `step` | `VARCHAR(16)` | NN | check `chk_mint_attempt_step IN ('MINT', 'TRANSFER')` (`MintStep`) |
| `idempotency_key` | `VARCHAR(128)` | NN | `uk_mint_attempt_idem UNIQUE (idempotency_key)` |
| `request_hash` | `VARCHAR(64)` | NN | SHA-256 of step/amount/destination/key |
| `status` | `VARCHAR(24)` | NN | check `chk_mint_attempt_status IN ('IN_FLIGHT', 'SUCCEEDED', 'UNKNOWN', 'FAILED_FINAL')` (`ExecutionAttemptStatus`) |
| `attempt_count` | `INTEGER` | NN, default `0` (Java initializes 1 on claim) | |
| `transaction_id` | `VARCHAR(128)` | nullable | set on confirmed chain txId (or pending body txId on attempt only) |
| `response_body` | `VARCHAR(2000)` | nullable | truncated raw SDK response |
| `last_error` | `VARCHAR(500)` | nullable | safe error code/label (never stack trace) |
| `next_poll_at`, `last_polled_at` | `TIMESTAMPTZ` | nullable | scheduler polling schedule |
| `started_at` | `TIMESTAMPTZ` | NN | used for `unknown-outcome-timeout` age |
| `updated_at` | `TIMESTAMPTZ` | nullable | |
| `version` | `BIGINT` | NN, default `0` | JPA `@Version` |

- Unique constraint `uk_mint_attempt_step UNIQUE (mint_id, step)` — guarantees at most one attempt row per logical step per mint.
- Index `idx_mint_attempt_poll (status, next_poll_at)`.

### `notification_outbox` (created in V2)

| Column | Physical type | Nullability / default | Notes |
|---|---|---|---|
| `id` | `UUID` | NN, PK | |
| `event_type` | `VARCHAR(64)` | NN | `OutboxEventType`: `OTP_EMAIL`, `PASSWORD_RESET_OTP`, `WELCOME_EMAIL`, `KYC_SUBMITTED_ADMIN`, `KYC_SUBMITTED_USER`, `KYC_STATUS_CHANGED`, `MINT_STATUS_CHANGED` |
| `recipient_email` | `VARCHAR(320)` | NN | PII in DB table — protect access |
| `payload_json` | `TEXT` | NN | non-sensitive template variables JSON |
| `sensitive_data` | `TEXT` | nullable | AES-GCM base64 OTP ciphertext; set to `NULL` on `markSent` |
| `dedupe_key` | `VARCHAR(160)` | NN | part of unique `uk_outbox_event_dedupe (event_type, dedupe_key)` |
| `status` | `VARCHAR(20)` | NN | `chk_outbox_status IN ('PENDING','PROCESSING','SENT','DEAD')` (`OutboxStatus`) |
| `attempts` | `INTEGER` | NN, default `0` | `chk_outbox_attempts (attempts >= 0 AND max_attempts > 0)` |
| `max_attempts` | `INTEGER` | NN, default `8` | covered by `chk_outbox_attempts` |
| `next_attempt_at` | `TIMESTAMPTZ` | NN | |
| `locked_at` | `TIMESTAMPTZ` | nullable | claim timestamp; rows locked > 120s treated stale and reclaimable |
| `last_error` | `VARCHAR(500)` | nullable | exception class simple name on send failure |
| `created_at` | `TIMESTAMPTZ` | NN | |
| `sent_at` | `TIMESTAMPTZ` | nullable | |
| `version` | `BIGINT` | NN, default `0` | JPA `@Version` |

- Index `idx_outbox_due (status, next_attempt_at)` supports claim query using `FOR UPDATE SKIP LOCKED`.

### `newsletter_subscribers` (created in V1, timestamp altered in V2)

- `id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY` (Java `Long`, `GenerationType.IDENTITY`).
- `email VARCHAR(255) NOT NULL` with `CONSTRAINT uk_newsletter_subscribers_email UNIQUE (email)` (normalized lowercase in service).
- `subscribed_at TIMESTAMPTZ NOT NULL` (converted to TIMESTAMPTZ and set NN in V2 after null backfill; Java `@PrePersist` sets `Instant.now()` if null).

## Relationship and locking notes

- **`users` to `wallets`:** one-to-many (`wallets.user_id`), JPA `User.wallets` mapped by `user`. A user can hold wallets on both networks and multiple addresses, but `(wallet_address, network)` is globally unique across users, so an address/network pair cannot be bound to two accounts at once.
- **`users` to `kyc_cases` to `kyc_documents`:** `users` 1:0..1 `kyc_cases` (`user_id` unique + FK); `kyc_cases` 1:N `kyc_documents` (`kyc_case_id` FK). `kyc_cases.current_document_id` is a denormalized pointer to the current `kyc_documents.id` kept consistent in the same transaction, protected by partial unique `uk_kyc_documents_one_current` so there is only one `is_current = true` row per case. `kyc_documents.user_id` also denormalizes the owner for direct owner-only lookup; both FKs reference consistent user/case aggregates written by `KycSubmissionPersistence`.
- **`users`/`wallets` to `mints`:** `mints` references both `user_id` and `wallet_id`. Services check `wallet.user.id == mint.user.id` on mint creation (`MintConventions.verifyWallet` checks wallet owner == caller, and request wallet is looked up by ID) — the DB FKs alone do not enforce that the referenced wallet belongs to `mints.user_id`, which is why the service-layer ownership check is essential and why `approve`/`execute` re-verify wallet ownership.
- **`mints` to audit and attempts:** `mint_audit_events.mint_id` and `mint_execution_attempts.mint_id` are real foreign keys to `mints(id)` (no `ON DELETE CASCADE` is declared — deleting a parent mint directly via SQL would be restricted while child rows exist; application code never deletes mints). Logical audit links such as `mint_audit_events.attempt_id`, `kyc_audit_events.kyc_case_id`, and `kyc_audit_events.kyc_document_id` intentionally have no FK so audit evidence and aggregate retention decisions do not conflict with foreign-key constraints.
