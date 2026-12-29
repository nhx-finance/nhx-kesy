# KYC Submission, Review, and Private Document Access Flow

This document covers only KYC (`/api/kyc` and `/api/admin/kyc`). KYC state and submissions are managed by case aggregates rather than by overwriting individual historical rows.

## Aggregate model and enums

Three persistence entities model KYC, all owned by KYC services:

| Entity | Table | Role |
|---|---|---|
| `KycCase` | `kyc_cases` | Aggregate root: exactly one row per user (`UNIQUE(user_id)`, FK `user_id` -> `users(id)`). Holds case `status`, `current_document_id` (logical pointer without DB FK), `assigned_reviewer_id`, `reviewer_id`, `reviewed_at`, `initiated_at`, `created_at`, `updated_at`, and `@Version` `version`. |
| `KycDocument` | `kyc_documents` | Immutable-per-version submission attempt snapshot: `submission_number` (1..N per case), `status` (its own `KycStatus`, including `SUPERSEDED`), `is_current` flag, name/DOB string/document type/document number snapshot, object keys, content types, SHA-256 hashes, byte sizes, reviewer fields, `customer_message`, `internal_notes`, `@Version` `version`, `submitted_at` (`TIMESTAMPTZ`, Java `Instant` `submittedAt`). |
| `KycAuditEvent` | `kyc_audit_events` | Append-only audit log (`id`, `kyc_case_id`, `kyc_document_id`, `actor_user_id`, `action`, `from_status`, `to_status`, `reason`, `trace_id`, `created_at`). No DB foreign keys on its UUID columns; PostgreSQL trigger `trg_kyc_audit_events_immutable` rejects UPDATE and DELETE; repository exposes only `save` and `findByKycCaseIdOrderByCreatedAtAsc`. |

`users.kyc_status` is a **derived projection** of case status maintained only by KYC services in the same transaction as case changes (`initiateKyc`, `KycSubmissionPersistence.persistSubmission`, `KycReviewService.reviewDecision`). User-facing and admin-facing KYC status logic reads case status first and falls back to `users.kyc_status` only when no case row exists.

`KycStatus` enum constants (exact spelling):

- `UNVERIFIED`
- `PENDING` (KYC case/user status value — not a mint status)
- `INITIATED`
- `SUBMITTED`
- `VERIFIED`
- `REJECTED`
- `RESUBMISSIONREQUIRED` (exact enum identifier, no underscore before `REQUIRED`)
- `SUPERSEDED` (used on old `kyc_documents` attempt rows when superseded)

Storage keys follow `kyc/{caseId}/{submissionId}/front-{randomUUID}.{ext}` and `kyc/{caseId}/{submissionId}/back-{randomUUID}.{ext}` — random UUID object keys with no PII or client filenames embedded.

**V6 backfill status consistency (physical migration rule):** when `V6__kyc_aggregate.sql` backfills legacy documents into cases, it sets `kyc_documents.status = CASE WHEN d.is_current THEN c.status ELSE 'SUPERSEDED' END`. A current document's backfilled `status` therefore equals `kyc_cases.status` **exactly** — a legacy `UNVERIFIED` case with a latest document has a current document with `status = 'UNVERIFIED'`, never a fabricated `'SUBMITTED'`. Non-current legacy documents get `status = 'SUPERSEDED'`. Runtime submissions created by `KycSubmissionPersistence` explicitly insert new documents with `status = KycStatus.SUBMITTED`.

## KYC case status diagram

```mermaid
stateDiagram-v2
    [*] --> UNVERIFIED : no case yet or default case
    UNVERIFIED --> INITIATED : POST /initiate
    PENDING --> INITIATED : POST /initiate
    UNVERIFIED --> SUBMITTED : POST /submit (auto-creates case)
    PENDING --> SUBMITTED : POST /submit (auto-creates case)
    INITIATED --> SUBMITTED : POST /submit
    RESUBMISSIONREQUIRED --> SUBMITTED : POST /submit directly allowed
    RESUBMISSIONREQUIRED --> INITIATED : POST /initiate also allowed
    REJECTED --> INITIATED : POST /initiate required before new submit
    INITIATED --> INITIATED : POST /initiate idempotent (unchanged)
    SUBMITTED --> SUBMITTED : POST /initiate returns unchanged (status SUBMITTED)
    SUBMITTED --> VERIFIED : review PATCH status VERIFIED
    SUBMITTED --> REJECTED : review PATCH status REJECTED (+ rejectionReason)
    SUBMITTED --> RESUBMISSIONREQUIRED : review PATCH status RESUBMISSIONREQUIRED (+ rejectionReason)
    VERIFIED --> [*] : terminal for initiation and submission (409 on re-initiate)
```

Guards behind the diagram (`KycService` and `KycSubmissionPersistence`):

- `initiateKyc` (pessimistic write lock on `User`):
  - `!user.enabled` -> `403` `ACCOUNT_DISABLED`.
  - `user.kycStatus == VERIFIED || caseStatus == VERIFIED` -> `409` `CONFLICT` (`KYC has already been verified`). Never downgrades verified status.
  - `caseStatus == SUBMITTED` -> returns 202 unchanged with `status="SUBMITTED"` and message `"KYC submission is already under review"`.
  - `caseStatus == INITIATED` (and case row exists) -> returns 202 unchanged (`INITIATED`).
  - Otherwise (`UNVERIFIED`, `PENDING`, `REJECTED`, `RESUBMISSIONREQUIRED`, or no case row) -> creates `KycCase` if absent, sets case status and `users.kyc_status` to `INITIATED`, sets `initiatedAt` if null and `updatedAt`, and writes `CASE_INITIATED` audit row (`fromStatus` prior status -> `INITIATED`).
- `submitDocuments` allowed case states (checked both before upload in `KycService.assertSubmissionAllowed` and again inside the DB transaction in `KycSubmissionPersistence.ensureCaseStatusAllowsSubmission`):
  - Allowed: `UNVERIFIED`, `PENDING` (auto-initiates/auto-creates case), `INITIATED`, `RESUBMISSIONREQUIRED`.
  - `VERIFIED` -> `409` (`KYC has already been verified`).
  - `SUBMITTED` -> `409` (`KYC submission is already under review`).
  - `REJECTED` -> `409` (`KYC was rejected. Re-initiate KYC before submitting new documents`) — client must call `/initiate` first.
  - Any unexpected other status (including `SUPERSEDED` if ever placed on a case) -> `409`.
  - Extra guard in persistence: if `user.kycStatus == SUBMITTED` while `kc.status != SUBMITTED` (inconsistent projection during race), throws `409` rather than double-submitting.

## Submission sequence — validation and upload outside TX, short atomic persistence TX

`KycService.submitDocuments` intentionally has **no `@Transactional` annotation**. Only `KycSubmissionPersistence.persistSubmission` opens the short database write transaction. Object storage I/O and scanner work never hold database row locks, and DB persistence exceptions are not disguised as storage errors.

```mermaid
sequenceDiagram
    autonumber
    participant C as User Client
    participant KC as KycController
    participant KS as KycService
    participant UR as UserRepository / KycCaseRepository
    participant DV as KycDocumentValidator
    participant MS as MalwareScanner (non-prod pass-through fallback; prod bean or explicit opt-in)
    participant DS as DocumentStorageService (Local or Azure)
    participant SP as KycSubmissionPersistence
    participant CL as KycStorageCleanupService
    participant DB as PostgreSQL
    participant OB as NotificationOutboxService

    C->>KC: POST /api/kyc/submit multipart: data=JSON, documentFront, documentBack?
    Note over KC: Multipart caps 10MB file / 25MB request; over-limit -> 413 PAYLOAD_TOO_LARGE
    KC->>KS: submitDocuments(currentUser.id, data, front, back) (no outer @Transactional)
    KS->>UR: findById(userId) (404 if missing)
    KS->>KS: Check user.enabled (403 ACCOUNT_DISABLED), user.kycStatus != VERIFIED (409), pre-check case status allows submit (409 else)
    KS->>KS: Metadata checks: fullName 2..200, dob past + age >= 18, documentNumber 3..64 regex ^[A-Za-z0-9 -]+$, normalize documentType
    KS->>DV: validate(canonicalType, front, back) — before upload
    loop Front and optional Back file
        DV->>DV: 1 byte..10 MiB size, basename safety, canonical MIME matches extension
        DV->>DV: Magic bytes (PNG sig, JPEG FF D8 FF..FF D9, PDF %PDF- in first 1024B and %%EOF in last 1024B)
        DV->>DV: Images: ImageIO dimensions 50..12000px, <=40M pixels, full reader.read(0) decode
        DV->>DV: SHA-256 per file; front hash != back hash
        DV->>MS: malwareScanner.scan(bytes, mime)
        MS-->>DV: MalwareScanResult (non-prod fallback PassThroughMalwareScanner always clean — NO AV; prod startup guard applies to bean creation)
    end
    DV-->>KS: ValidatedKycFiles (canonical ext/mime/hashes/bytes)
    Note over KS: UUID-based object keys under kyc/{caseId}/{submissionId}/... — attemptedKeys list tracks each key before store() call
    KS->>DS: store(frontKey, ...) outside DB TX
    opt backKey non-null
        KS->>DS: store(backKey, ...) outside DB TX
    end
    alt Storage upload failure OR DB persistence failure (caught as Exception e)
        KS->>DS: compensateUploadedObjects: for each attempted key try storageService.delete(key) (outside business TX)
        alt One or more deletes threw exceptions
            KS->>CL: recordFailedDeletes(failedKeys, "COMPENSATION_DELETE_FAILED") — @Transactional fresh TX after failed persistSubmission already rolled back
            CL->>DB: Insert deduped kyc_storage_cleanup_tasks rows (unique object_key, attempts=0, next_attempt_at=now+30s); commit
            Note over KS: If recordFailedDeletes itself throws, KS logs error server-side and still rethrows original failure
        end
        alt Original e is a RuntimeException (StorageException, DataIntegrityViolationException, OptimisticLockingFailureException, BaseException, other runtime)
            KS-->>C: Rethrow original RuntimeException unchanged -> GlobalExceptionHandler maps real status/code (StorageException 503, integrity 409/400, optimistic 409, BaseException status, other runtime 500 static detail)
        else Non-runtime checked exception (defensive branch)
            KS-->>C: Wrap in StorageException -> HTTP 503 (static 5xx detail)
        end
    else Uploads and persistence succeed
        KS->>SP: persistSubmission(userId, caseId, submissionId, request, canonicalType, files, frontKey, backKey)
        SP->>DB: Begin @Transactional; PESSIMISTIC_WRITE lock User (re-check enabled and not VERIFIED)
        SP->>DB: findByIdForUpdate(caseId) or findByUserIdForUpdate(userId) on KycCase (create UNVERIFIED + initiatedAt=now if none); ensureCaseStatusAllowsSubmission (re-check -> 409 if race winner already submitted)
        SP->>DB: Prior current KycDocument -> is_current=false; if status != VERIFIED set status=SUPERSEDED; flush() (partial unique uk_kyc_documents_one_current)
        SP->>DB: Persist new KycDocument (submissionNumber=count+1, status=SUBMITTED, isCurrent=true, dob ISO string, object keys, hashes, MIME, sizes); flush()
        SP->>DB: Update kc.currentDocumentId, kc.status=SUBMITTED, kc.updatedAt; user.kycStatus=SUBMITTED; flush()
        SP->>DB: Insert KycAuditEvent SUBMISSION_CREATED (append-only table)
        SP->>OB: Enqueue KYC_SUBMITTED_ADMIN (if admin email configured) and KYC_SUBMITTED_USER in notification_outbox — SAME TX
        SP->>DB: Commit TX (@Version on case incremented; new doc version 0)
        SP-->>KS: Saved KycDocument
        KS-->>KC: KycSubmissionResponse(kycId=case UUID, submissionId=doc UUID, status=SUBMITTED)
        KC-->>C: HTTP 202 Accepted
    end
```

### File validation details (`KycDocumentValidator`)

- Document type normalization (`normalizeDocumentType`) trims and uppercases, converts `-` to `_` and whitespace runs to `_`, then maps accepted aliases:
  - `NATIONAL_ID` (also `NATIONALID`, `ID`, `NATIONAL_ID_CARD`, `NATIONALIDCARD`)
  - `PASSPORT`
  - `DRIVERS_LICENSE` (also `DRIVER_LICENSE`, `DRIVERSLICENSE`, `DRIVERLICENSE`, `DRIVERS_LICENCE`, `DRIVER_LICENCE`)
  - Unknown -> `InvalidDocumentException` (`400` `INVALID_DOCUMENT`).
- Back file is required for `NATIONAL_ID` and `DRIVERS_LICENSE` (`hasContent` treats null or `isEmpty()` with blank original filename as absent); optional for `PASSPORT`. If `documentBack` is omitted on `PASSPORT`, `document_back_path` and related back metadata are null and `GET .../content?side=back` later returns `404`.
- MIME is `file.getContentType().trim().toLowerCase(Locale.ROOT)` and must be canonical (`image/jpeg`, `image/png`, `application/pdf` — `image/jpg` rejected). Extension (lowercased) must map to the same format (`jpg` for `.jpg` or `.jpeg`, `png`, `pdf`).
- Metadata `dob` in `kyc_documents.dob` is stored as a `VARCHAR` ISO date string (`request.getDob().toString()`), whereas `users.dob` is `DATE`. `submitDocuments` does not update `users.dob` or other profile fields.
- `MalwareScanner` is a port (`MalwareScanResult scan(byte[] content, String contentType)`); built-in antivirus scanning is **not implemented** in this repository. `MalwareScanner` is invoked for front and each present back file after byte/magic/dimension checks; a scanner exception (other than `InvalidDocumentException`) is wrapped as `InvalidDocumentException` ("Document security scan could not be completed"), and `null` or `clean=false` result throws `InvalidDocumentException` ("Document failed security malware screening") — both `400` `INVALID_DOCUMENT`.

**Malware scanner bean configuration and production guard (`KycScannerConfig`):**

- `KycScannerConfig.passThroughMalwareScanner(KycProperties properties, Environment environment)` is a `@Bean` annotated `@ConditionalOnMissingBean(MalwareScanner.class)` — it is **never** created if an application supplies its own `MalwareScanner` bean (e.g. a real ClamAV or Microsoft Defender quarantine client). When a custom `MalwareScanner` bean is registered so that this `@ConditionalOnMissingBean` condition is satisfied, `passThroughMalwareScanner` is not created and its `allow-unscanned` check is not evaluated.
- Inside the fallback bean method:
  - `boolean prod = Arrays.asList(environment.getActiveProfiles()).contains("prod")`.
  - If `prod && !properties.allowUnscanned()` -> throws `IllegalStateException` ("Production requires a MalwareScanner bean (ClamAV/Defender); pass-through requires explicit app.kyc.allow-unscanned=true opt-in") — **application startup fails**.
  - Otherwise returns `new PassThroughMalwareScanner()` (always `cleanResult()`, performs **no AV scanning**).
- `KycProperties.allowUnscanned` binds `app.kyc.allow-unscanned` from `${ALLOW_UNSCANNED_KYC:false}` in `application.yml` (defaults to `false`). Non-prod profiles (`dev`, `local`, `test`) allow pass-through fallback without opt-in. In `prod`, only explicit risk acceptance (`ALLOW_UNSCANNED_KYC=true`) permits startup with the pass-through fallback. Verified by `KycScannerConfigTest` (`prodWithoutRealScannerFailsStartupUnlessExplicitlyOptedIn`, `nonProdAllowsDefaultPassThroughForLocalAndTests`).

### Compensation semantics, exception mapping and durable cleanup (`KycStorageCleanupService`, `KycStorageCleanupScheduler`)

- **Attempt tracking before store calls:** `KycService` adds `frontKey` (and `backKey` before back store when present) to `attemptedKeys` *before* calling `storageService.store`. So if a store call partially fails or a later back upload or DB persistence fails, every key that was attempted for upload is included in cleanup.
- **`compensateUploadedObjects(List<String> keys, UUID userId, UUID caseId)`:**
  - Loops over `keys` and calls `storageService.delete(key)`. Failures per key are caught individually, added to `failedDeletes`, and logged at `warn` with user ID, case ID, and `ex.getClass().getSimpleName()` (no object key path needed in log? object keys are UUID-only non-PII, but log line omits key).
  - If `failedDeletes` is non-empty, calls `storageCleanupService.recordFailedDeletes(failedDeletes, "COMPENSATION_DELETE_FAILED")` inside a nested `try/catch`. If `recordFailedDeletes` itself throws, logs at `error` (`"Failed to persist orphan cleanup tasks..."` with class simple name and stack trace) and still proceeds to rethrow the original failure.
- **`KycStorageCleanupService.recordFailedDeletes` (`@Transactional`):**
  - Runs as its own top-level transaction because `submitDocuments` is not transactional and `persistSubmission`'s inner transaction has already rolled back before its exception reached `submitDocuments` catch block (or `recordFailedDeletes` is called through the injected Spring proxy bean `storageCleanupService`, so `@Transactional` proxy applies). Commits independently of the rolled-back business submission.
  - Null/empty `objectKeys` -> immediate return. `safeReason` = `"CLEANUP_REQUIRED"` if reason null else `reason.substring(0, Math.min(64, reason.length()))` (current caller passes `"COMPENSATION_DELETE_FAILED"`).
  - For each non-null/non-blank key: checks `repository.findByObjectKey(key).isEmpty()` before saving `KycStorageCleanupTask` with `objectKey = key`, `reason = safeReason`, `attempts = 0`, `nextAttemptAt = now.plusSeconds(30)` (first eligible retry after 30s), `createdAt = now`. DB constraint `uk_kyc_storage_cleanup_object_key UNIQUE (object_key)` also enforces uniqueness. `KycStorageCleanupTaskRepository` has `findByObjectKey`, `findDue`, and inherited `JpaRepository` methods.
- **Durable retry scheduler and `processBatch()`:**
  - `KycStorageCleanupScheduler` is `@Component` annotated `@ConditionalOnProperty(prefix = "app.kyc", name = "cleanup-enabled", havingValue = "true", matchIfMissing = true)` — enabled by default in `dev`/`prod`, explicitly `false` in `application-test.yml`. Scheduled `@Scheduled(fixedDelayString = "${app.kyc.cleanup-interval:60s}")` (default 60s, property overridable).
  - `public int processBatch()` on `KycStorageCleanupService`:
    1. Short `transactionTemplate.execute` read fetches up to 50 due tasks via `repository.findDue(now, PageRequest.of(0, 50))` (`nextAttemptAt <= now` ordered `nextAttemptAt asc`) and maps to local `TaskRef(id, objectKey)` records; transaction ends before HTTP/storage calls.
    2. For each `TaskRef`, calls `storageService.delete(ref.objectKey())` **outside** any transaction. On success runs `transactionTemplate.executeWithoutResult` deleting the cleanup row by ID (`repository.deleteById`) and increments `completed` counter. Returns total `completed` count at end.
    3. On exception from storage delete (or row delete), opens a short `transactionTemplate` update finding task by ID (if still present — guards multi-instance overlap), incrementing `attempts`, setting `nextAttemptAt = Instant.now(clock).plus(Duration.ofSeconds(backoffSeconds))` where `backoffSeconds = Math.min(3600L, 30L * (1L << Math.min(attempts, 7)))` (attempt 1 -> 60s, 2 -> 120s, 3 -> 240s, 4 -> 480s, 5 -> 960s, 6 -> 1920s, 7+ -> capped at 3600s/1 hour), and `lastError = e.getClass().getSimpleName()` (sanitized class simple name only; never stack trace or raw storage error text).
  - Failed tasks never move to a terminal `DEAD` status — they stay in `kyc_storage_cleanup_tasks` and keep retrying until object deletion succeeds and removes the row (or operator intervention). Monitor table size operationally (`KycStorageCleanupServiceTest` verifies task dedupe, successful delete + row removal, and failure backoff/last_error).
  - Multi-instance note: `findDue` uses a JPQL query without `FOR UPDATE SKIP LOCKED` locking — two instances could pick the same due task concurrently, which is safe because `DocumentStorageService.delete` is idempotent (`Files.deleteIfExists` locally and `deleteIfExists` on Azure blob) and failure bookkeeping checks `findById(...).ifPresent`. (Outbox emails, by contrast, do use `FOR UPDATE SKIP LOCKED`.) Claimed rows get a 60s `nextAttemptAt` lease updated inside the claim transaction to reduce duplicate concurrent picks.
- **Exception mapping after compensation (`KycService.submitDocuments` catch block):**
  - Catch block does three things in order: `compensateUploadedObjects(...)`, `log.warn("KYC submission failed for user {} case {} reason={}", ..., e.getClass().getSimpleName())`, then exception rethrow:
    - If `e instanceof RuntimeException runtimeException` -> `throw runtimeException` (**original exception unchanged** — no `StorageException` wrapping for runtime failures from persistence or storage).
    - Else (checked non-runtime `Exception`) -> `throw new StorageException("Failed to store KYC submission. Please try again.", e)` (`503`).
  - Resulting HTTP mappings through `GlobalExceptionHandler`:
    - `StorageException` (`503` `STORAGE`, static 5xx detail `"An unexpected error occurred. Please try again later."`) — from storage `store`/`open` failures or `LocalFileStorageService`/`AzureBlobStorageService` exceptions.
    - `DataIntegrityViolationException` -> SQLState `23505` `409` `DUPLICATE_RESOURCE`, `23503` `409` `FOREIGN_KEY_VIOLATION`, `23502` `400` `MISSING_REQUIRED_FIELD`, other `409` `DATA_INTEGRITY_VIOLATION` (static detail).
    - `OptimisticLockingFailureException` / `OptimisticLockException` -> `409` `CONCURRENT_MODIFICATION` (concurrent KYC version conflicts from inner persistence TX surface as `409` `CONCURRENT_MODIFICATION` or `409` `CONFLICT` from explicit state/lock guards, not `503`).
    - `BaseException` (`ConflictException`, `AccountDisabledException`, `ValidationException`, etc.) -> its own status and code (`409` `CONFLICT`, `403` `ACCOUNT_DISABLED`, `400` `VALIDATION_FAILED`, ...).
    - Any other unexpected `RuntimeException` -> `500` `INTERNAL_ERROR` with static safe detail (stack trace logged server-side only).

## Admin review decision flow (`KycReviewService`)

`PATCH /api/admin/kyc/{kycId}/status` (`AdminKycController.reviewDecision`, URL rule `/api/admin/kyc/**` `hasAnyRole("ADMIN", "KYC_REVIEWER")` and method `@PreAuthorize` `ADMIN` or `KYC_REVIEWER`, CSRF required). Reviewer ID is `reviewer.getId()` from `@AuthenticationPrincipal UserPrincipal` — never accepted from request JSON.

```mermaid
sequenceDiagram
    autonumber
    participant Rev as Admin / KYC Reviewer Client
    participant AC as AdminKycController
    participant RS as KycReviewService
    participant DB as PostgreSQL (User, KycCase, KycDocument)
    participant OB as NotificationOutboxService

    Rev->>AC: PATCH /api/admin/kyc/{kycId}/status (X-XSRF-TOKEN)
    Note over AC: @PreAuthorize hasAnyRole('ADMIN','KYC_REVIEWER')
    AC->>RS: reviewDecision(targetId=kycId, request=UpdateKycStatusRequest, reviewerId=principal.id)
    RS->>RS: Validate reviewerId non-null (403), status non-null (400); locateTarget: find KycDocument by targetId else KycCase by targetId -> currentDocumentId (404 if missing)
    RS->>DB: entityManager.find(User, userId, PESSIMISTIC_WRITE) (lock applicant user)
    RS->>DB: kycCaseRepository.findByIdForUpdate(caseId) (PESSIMISTIC_WRITE lock on KycCase)
    RS->>DB: kycDocumentRepository.findById(lookup.documentId) (target submission row)
    RS->>RS: Check reviewerId != applicant user.id (else 403 FORBIDDEN self-review)
    RS->>RS: Check kc.currentDocumentId == targetDoc.id (else 409 CONFLICT stale/superseded submission)
    RS->>RS: Check request.expectedVersion == null or equals kc.version (else 409 CONFLICT)
    RS->>RS: Check target in {VERIFIED, REJECTED, RESUBMISSIONREQUIRED} (else 400 BAD_REQUEST)
    RS->>RS: Check kc.status == SUBMITTED && targetDoc.status == SUBMITTED (else 409 CONFLICT already reviewed / non-submitted)
    RS->>RS: For REJECTED / RESUBMISSIONREQUIRED: rejectionReason non-blank and <=2000 chars (else 400); reviewerNotes <=4000 (else 400)
    RS->>DB: Update kc.status, kc.reviewerId, kc.reviewedAt, kc.updatedAt; update targetDoc status, reviewerId, reviewedAt, customerMessage, internalNotes; update user.kycStatus = target
    RS->>DB: KycAuditSupport.record STATUS_CHANGED (from SUBMITTED -> target, reason = customerReason truncated to 500, actor = reviewerId, traceId from MDC)
    RS->>OB: enqueueForUser KYC_STATUS_CHANGED with vars {status, firstName, notes: customerReason if present} — NEVER includes reviewerNotes (dedupe kyc-status:{caseId}:{target}:{docId})
    RS->>DB: entityManager.flush() -> @Version increments kc.version (optimistic locking also protects row); commit TX
    RS-->>AC: KycReviewResponse {caseId, submissionId, status, version, reviewedAt}
    AC-->>Rev: HTTP 200 OK application/json
```

Key invariants:

1. **Only current active submission:** `kc.getCurrentDocumentId().equals(targetDoc.getId())` rejects decisions against superseded or old attempt IDs with `409` `CONFLICT`. Passing a case ID resolves to the current document at lookup time and still re-checks under lock; passing an old superseded document ID directly fails the `current_document_id` equality check. Note `locateTarget` runs before row locks are acquired, and `findById(lookup.documentId())` re-reads targetDoc inside the lock — the explicit `currentDocumentId` comparison under `KycCase` lock is the authoritative check.
2. **One decision on `SUBMITTED`:** once reviewed, case and document status are `VERIFIED`, `REJECTED`, or `RESUBMISSIONREQUIRED` (no longer `SUBMITTED`), so a second `PATCH` on the same case or document gets `409` `CONFLICT` — a new submission via `submit` (or `/initiate` first for `REJECTED`) is required before further review decisions.
3. **Expected version + optimistic lock:** optional `expectedVersion` compares against `kc.getVersion()` and throws `409` `CONFLICT` on mismatch; `@Version` on `KycCase` and `KycDocument` also guards concurrent JPA updates (`OptimisticLockingFailureException` -> `409` `CONCURRENT_MODIFICATION` via `GlobalExceptionHandler`).
4. **Internal vs customer-safe text:**
   - `reviewerNotes` -> `kyc_documents.internal_notes` only. It is never added to audit `reason`, never added to outbox variables, and never returned by `GET /api/kyc/status` or `KycReviewResponse` or `KycCaseAdminResponse`.
   - `rejectionReason` (customer-safe) -> `kyc_documents.customer_message` (trimmed), also returned in `rejectionReason` field of `GET /api/kyc/status` while case status is `REJECTED` or `RESUBMISSIONREQUIRED`, and passed to outbox variable `notes` for customer email templates. `OutboxEmailSender` renders `notes` with Thymeleaf `th:text` (`email-kyc-rejected.html` and `email-kyc-update.html`), avoiding HTML injection.
   - For `RESUBMISSIONREQUIRED`, `OutboxEmailSender.select` switch on `status` matches `VERIFIED` (approved template), `REJECTED` (rejected template), `SUBMITTED` (submitted template), and default (`email-kyc-update` template) — so `RESUBMISSIONREQUIRED` uses `email-kyc-update.html` (which also renders `notes`).

### KYC admin list DTO projection

`GET /api/admin/kyc` (`KycReviewService.listCases`) queries current documents (`d.current = true`) joined fetch to `kycCase` and `user`, filtered by `case.status` when `status` param is non-null (`findCurrentByCaseStatus`), sorted by `doc.submittedAt` desc with `PageRequest`.

`KycCaseAdminResponse` fields (exact):

`caseId`, `currentSubmissionId`, `userId`, `fullName`, `documentType`, `documentNumberMasked` (`"****" + last 4` or `"****"` when length < 4), `status` (case status), `submissionStatus` (document status), `version` (case version), `reviewerId` (`doc.reviewerId`), `reviewedAt` (`doc.reviewedAt`), `submittedAt` (`doc.submittedAt`, `Instant` backed by `TIMESTAMPTZ` `submitted_at`).

It never includes `email`, `dob`, unmasked `documentNumber`, `internalNotes`, `customerMessage`, object keys, or URLs.

## Private document download and URL issuance (`KycFileService`)

All three access paths verify role/ownership before resolving object keys, and audit every successful open or URL issuance in a short `@Transactional` method:

```mermaid
flowchart TD
    Req["Incoming file request"] --> Which{"Which route?"}
    Which -- "GET /api/kyc/files/{documentId}/content" --> Own["KycFileService.openForOwner(documentId, side, currentUser.id)"]
    Which -- "GET /api/admin/kyc/files/{documentId}/content" --> AdmS["@PreAuthorize ADMIN or KYC_REVIEWER -> KycFileService.openForAdmin(documentId, side, reviewer.id)"]
    Which -- "POST /api/admin/kyc/files/{documentId}/download-url" --> AdmU["@PreAuthorize ADMIN or KYC_REVIEWER + CSRF -> KycFileService.createAdminDownloadUrl(...)"]

    Own --> OFind["KycDocumentRepository.findById(documentId); check doc.user.id == currentUser.id"]
    OFind -- "Missing or wrong owner" --> NF["ResourceNotFoundException -> HTTP 404 RESOURCE_NOT_FOUND (does not reveal other user's doc exists)"]
    AdmS --> AFind["findDocument(documentId) (404 if missing; any current or superseded doc may be read by staff)"]
    OFind -- "Owner match" --> Key["resolveObjectKey(doc, side): normalize side (front/back else 400 BAD_REQUEST); key must exist else 404"]
    AFind --> Key
    Key --> Open["DocumentStorageService.open(objectKey) -> StorageObjectContent(inputStream, contentType, sizeBytes)"]
    Open -- "Missing file / blob" --> NF2["ResourceNotFoundException -> 404; storage failure -> StorageException -> 503 (static detail)"]
    Open --> AuditD["KycAuditSupport.record DOCUMENT_DOWNLOADED (status unchanged -> status, actor = userId or reviewerId, MDC traceId); commit TX"]
    AuditD --> Stream["KycFileService.buildStreamResponse: Content-Type, Content-Length, Content-Disposition attachment kyc-document-front|back.ext, X-Content-Type-Options nosniff, Cache-Control no-store, private; body StreamResource"]

    AdmU --> UFind["findDocument -> resolveObjectKey (same side & key rules)"]
    UFind --> TTL["effectiveTtl = min(kycProperties.downloadUrlTtl() default 2m, max 5m)"]
    TTL --> CreateURL["storageService.createReadUrl(objectKey, effectiveTtl, downloadFileName)"]
    CreateURL --> AuditU["Record DOWNLOAD_URL_ISSUED audit row; commit TX"]
    AuditU --> URLType{"Optional<URI> external returned?"}
    URLType -- "AzureBlobStorageService: yes" --> SAS["200 DownloadUrlResponse {url: blob SAS URL (read-only r permission, <=5 min), expiresAt: now+effectiveTtl, externalUrl: true}"]
    URLType -- "LocalFileStorageService: Optional.empty()" --> REL["200 DownloadUrlResponse {url: /api/admin/kyc/files/{documentId}/content?side=..., expiresAt: null, externalUrl: false} (still requires auth)"]
```

Implementation facts to keep straight:

- `side` query parameter defaults to `"front"` on all three endpoints. Values other than `front` or `back` (case-insensitive after trim) throw `BadRequestException` -> `400` `BAD_REQUEST`. A valid side whose file was never uploaded (e.g. passport back) returns `404`.
- Owner download (`openForOwner`) allows the owner to stream their own current or superseded documents; non-owners get `404` (not `403`), preventing cross-user document enumeration. Admin/reviewer `openForAdmin` and `createAdminDownloadUrl` do not require `is_current` and do not check whether reviewer is assigned to that case (role `ADMIN` or `KYC_REVIEWER` is sufficient).
- Both download audit and download-URL audit rows are written **before** the HTTP body finishes streaming (the transaction commits when the service method returns `StorageObjectContent` holding the open `InputStream`). If the client disconnects mid-stream, the `DOCUMENT_DOWNLOADED` audit row remains.
- SAS generation (`AzureBlobStorageService.createReadUrl`): `BlobSasPermission.parse("r")` (read-only), `startTime` = now minus 5 minutes (clock skew tolerance), `expiry` = now plus effective TTL, `contentDisposition` attachment with sanitized filename (non `[A-Za-z0-9._-]` chars replaced with `_`, max 120 chars). Container is expected to remain private. SAS URLs are never logged and never returned in list responses.
- Object storage failure exception translation: `AzureBlobStorageService.open` translates blob status `404` to `ResourceNotFoundException` (`404`) and other blob errors to `StorageException` (`503` `STORAGE` with static client detail). `LocalFileStorageService` never returns `createReadUrl` URIs (`Optional.empty()`).
