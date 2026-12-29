# Architecture details, ADRs, and summary

Full Mermaid component and mint sequence diagrams, core module tables, external boundaries, ADR links, and resume summary. [Back to README](../README.md)

## Architecture diagrams and modules

Detailed diagrams and references live in [`architecture/`](../architecture/):
[`high-level-architecture.md`](../architecture/high-level-architecture.md),
[`entity_relationship.md`](../architecture/entity_relationship.md),
[`user-authentication-flow.md`](../architecture/user-authentication-flow.md),
[`kyc-submission-flow.md`](../architecture/kyc-submission-flow.md),
[`mint_request_flow.md`](../architecture/mint_request_flow.md),
[`centralized-exception-handling-flow.md`](../architecture/centralized-exception-handling-flow.md), and
[`deployment_architecture.md`](../architecture/deployment_architecture.md).

### High-level component diagram

```mermaid
flowchart TB
    Client["Browser SPA / Mobile / Admin Operator"] --> Filters["TraceIdFilter -> SecurityFilterChain -> JwtAuthenticationFilter"]
    Filters --> AuthC["AuthController"]
    Filters --> UserC["UserController"]
    Filters --> WalletC["WalletController"]
    Filters --> KycC["KycController"]
    Filters --> KesyC["KesyController"]
    Filters --> AdminC["AdminUserController / AdminKycController / AdminMintController"]
    Filters --> NlC["NewsletterController"]
    Filters --> WebhookC["PaymentWebhookController"]

    AuthC --> AuthS["AuthService / OtpService / RateLimitService"]
    UserC --> UserS["UserService"]
    WalletC --> WalletS["WalletVerificationService"]
    KycC --> KycS["KycService / KycFileService"]
    AdminC --> KycR["KycReviewService"]
    KycS --> KycP["KycSubmissionPersistence / KycDocumentValidator"]
    KesyC --> MintR["MintRequestService"]
    AdminC --> MintW["MintWorkflowService"]
    AdminC --> MintE["MintExecutionService"]
    AdminC --> PayC["PaymentConfirmationService"]
    WebhookC --> PayC

    AuthS --> OutboxS["NotificationOutboxService"]
    KycP --> OutboxS
    KycR --> OutboxS
    MintR --> OutboxS
    MintW --> OutboxS
    PayC --> OutboxS

    AuthS --> AuthRepos["User / Otp / RefreshToken / RevokedAccessToken Repositories"]
    WalletS --> WalletRepos["Wallet / WalletChallenge Repositories"]
    KycP --> KycRepos["KycCase / KycDocument / KycAuditEvent Repositories"]
    MintR --> MintRepos["Mint / MintAuditEvent / MintExecutionAttempt Repositories"]
    OutboxS --> OutboxRepo["NotificationOutboxRepository"]

    AuthRepos --> PG[("PostgreSQL 16 via JPA and Flyway")]
    WalletRepos --> PG
    KycRepos --> PG
    MintRepos --> PG
    OutboxRepo --> PG

    KycS --> Storage["DocumentStorageService: LocalFileStorageService or AzureBlobStorageService"]
    WalletS --> Mirror["OnChainAccountVerifier: HederaMirrorNodeAccountVerifier"]
    Mirror --> MirrorAPI["Hedera Mirror Node /api/v1/accounts/{accountId}"]
    MintE --> ExecTx["MintExecutionTransactions"]
    MintE --> SDK["AdminMintService HTTP client"]
    SDK --> TokenSDK["External Token Issuance SDK /api/mint, /api/token/transfer, status-path"]
    OutboxRelay["NotificationOutboxRelay + OutboxEmailSender"] --> OutboxRepo
    OutboxRelay --> SMTP["SMTP Server / MailHog"]
```

### Core modules

| Layer | Main classes | Responsibility |
|---|---|---|
| Controllers | `AuthController`, `UserController`, `WalletController`, `KycController`, `AdminKycController`, `KesyController`, `AdminMintController`, `AdminUserController`, `NewsletterController`, `PaymentWebhookController` | HTTP mapping, validation annotations, `@PreAuthorize` role checks, response status and cookie headers |
| Auth and security | `AuthService`, `OtpService`, `RateLimitService`, `UserService`, `JwtTokenProvider`, `JwtAuthenticationFilter`, `CustomUserDetailsService`, `SecurityConfig`, `CorsProperties` | Signup, OTP lifecycle, cookie sessions, refresh rotation and replay detection, password reset, JWT validation, CSRF, CORS, RBAC |
| Wallet | `WalletVerificationService`, `WalletAddressNormalizer`, `WalletSignatureCodec`, `OnChainAccountVerifier` (`HederaMirrorNodeAccountVerifier`) | Canonical challenge creation, Hedera signature verification outside DB transactions, on-chain key/network/account verification via Mirror Node, short atomic activation transaction, wallet activation |
| KYC | `KycService`, `KycSubmissionPersistence`, `KycReviewService`, `KycFileService`, `KycDocumentValidator`, `MalwareScanner` (port; `KycScannerConfig` guard and non-prod `PassThroughMalwareScanner`), `KycStorageCleanupService`, `KycStorageCleanupScheduler` | Case initiation, upload outside DB transaction with compensation plus durable cleanup retry on failed deletes, atomic short persistence transaction, review decisions, private streaming/SAS access |
| Mint | `MintRequestService`, `MintStateMachine`, `MintWorkflowService`, `MintExecutionService`, `MintExecutionTransactions`, `PaymentConfirmationService`, `MintReconciliationScheduler`, `MintAuditService`, `AdminMintService` | Idempotent request intake, payment verification, four-eyes approval, fail-closed execution confirmation, stable-key mint/transfer legs, reconciliation |
| Notifications | `NotificationOutboxService`, `NotificationOutboxRelay`, `OutboxRelayTransactions`, `OutboxEmailSender`, `OutboxCipher` | Transactional outbox insert, `FOR UPDATE SKIP LOCKED` claiming, Thymeleaf rendering and SMTP delivery with backoff |
| Cross-cutting | `GlobalExceptionHandler`, `ProblemDetailWriter`, `TraceIdFilter`, `FinancialDatabaseMetrics`, `FinancialMetrics` | RFC 7807 problem responses, trace correlation, DB gauges and outbox delivery counters |

### External integration boundaries

| Boundary | Code entry point | Configuration keys | Current status and honest limits |
|---|---|---|---|
| PostgreSQL 16 | Spring Data JPA repositories, JdbcTemplate gauges, Flyway | `spring.datasource.*` (`DB_HOST`, `DB_PORT`, `DB_NAME`, `DB_USERNAME`, `DB_PASSWORD`) | Active in every profile. Flyway owns DDL (V1–V7); 15 application tables; `ddl-auto: validate`. |
| Local document storage | `LocalFileStorageService` (`DocumentStorageService`) | `storage.local.base-path` (`STORAGE_LOCAL_PATH`, default `./target/kyc-storage`) | Bean active on profiles `dev`, `local`, `test`. Returns relative object keys only; no external URLs. |
| Azure Blob Storage | `AzureBlobStorageService`, `AzureBlobConfig` (`BlobContainerClient`) | `spring.cloud.azure.storage.blob.account-name` / `container-name` / `account-key` (`STORAGE_ACCOUNT_NAME`, `STORAGE_CONTAINER_NAME`, `STORAGE_ACCOUNT_KEY`) | `@Profile("prod")` only. Azure Spring auto-configuration is excluded; this app creates the container client explicitly. Private read SAS URLs use default TTL `2m` (`app.kyc.download-url-ttl`) capped at `5m`. |
| Hedera Mirror Node | `HederaMirrorNodeAccountVerifier` implementing `OnChainAccountVerifier`, called by `WalletVerificationService` | `app.wallet.mirror-node-url` (`HEDERA_MIRROR_NODE_URL`), `app.wallet.mirror-network` (`HEDERA_MIRROR_NETWORK`) | Active HTTP GET `/api/v1/accounts/{accountId}`. Enforces wallet network == configured mirror network (`mirrorNetwork` always resolved via `WalletProperties` in Spring; startup fails fast with `IllegalArgumentException` if `mirror-network` is blank and URL name has neither `mainnet` nor `testnet`). Cross-checks mirror response `account` field when present as a non-blank string and on-chain public key. Connect timeout 5s, read timeout 10s. Called outside DB transactions/row locks. |
| External token issuance SDK | `AdminMintService` called by `MintExecutionService` (and `MintReconciliationScheduler` when enabled) | `sdk.url` (`SDK_URL`), `sdk.sdk-api-key` (`SDK_API_KEY`), `sdk.connect-timeout` (5s), `sdk.read-timeout` (20s), `sdk.status-path` (`/api/operations/{key}`), `sdk.idempotency-guaranteed` (default `false`) | Active boundary for `POST /api/mint`, `POST /api/token/transfer`, and status GET. Sends `Authorization: Bearer <sdk-api-key>`, `Idempotency-Key` and `X-Request-ID`. Fail-closed confirmation contract: requires explicit known `status`, explicit chain-oriented txId field (not generic `id`), and verified token amount on MINT leg; missing/unverified fields route to `UNKNOWN` submitted or `RECONCILIATION_REQUIRED` holds rather than guessing. Blind re-POST after `NOT_FOUND` only when `sdk.idempotency-guaranteed=true`. |
| SMTP and MailHog | `OutboxEmailSender` via Spring `JavaMailSender`; scheduled `NotificationOutboxRelay` | `spring.mail.*` (`MAIL_HOST`, `MAIL_PORT`, `MAIL_USERNAME`, `MAIL_PASSWORD`), `app.outbox.enabled`, `app.outbox.poll-interval` (default `5s`) | Active when `app.outbox.enabled=true` (default and dev/prod). Relay sends outside DB transactions, retries with backoff `min(900, 10 * 2^min(attempts, 6))` seconds (max 640s), and moves to `DEAD` after `max_attempts` (8). `management.health.mail.enabled: false` keeps SMTP outages from failing `/actuator/health`. |
| KYC malware scanner port | `MalwareScanner` interface invoked by `KycDocumentValidator`; `KycScannerConfig` fallback bean | `app.kyc.allow-unscanned` (`ALLOW_UNSCANNED_KYC`, default `false`) | **Port + startup guard implemented; built-in AV engine not implemented.** Non-prod profiles fall back to `PassThroughMalwareScanner` (always clean, no AV scan) when no `MalwareScanner` bean is registered. With `prod` active, startup fails fast (`IllegalStateException`) unless a real `MalwareScanner` bean (e.g. ClamAV/Defender integration) is registered OR an operator explicitly sets `app.kyc.allow-unscanned=true` (`ALLOW_UNSCANNED_KYC=true`) as a risk-acceptance override. |
| KYC orphan storage cleanup | `KycStorageCleanupService`, `KycStorageCleanupScheduler`, `KycStorageCleanupTaskRepository` -> `kyc_storage_cleanup_tasks` (V7) | `app.kyc.cleanup-enabled` (default `true`, `false` in `application-test.yml`), `app.kyc.cleanup-interval` (default `60s`) | Internal persistence/storage cleanup boundary, not an external service. Records keys whose compensation delete failed into durable DB tasks and retries deletion outside DB transactions with exponential backoff (cap 3600s). |
| Multisig API | `UnsignedTransactionService` -> `POST {multisig.api.url}/api/transactions` | `multisig.api.url` (`MULTISIG_API_URL`, default `http://localhost:8082`), `multisig.account-id`, `multisig.network` | **Optional/unwired boundary:** the Spring bean exists, but no controller or active mint workflow calls `UnsignedTransactionService` today. `multisig.account-id` defaults to blank and is not used by `MintExecutionService`. |

### Payment-gated mint sequence diagram

All names below are real classes in `src/main/java/com/javaguy/nhx/`:

```mermaid
sequenceDiagram
    autonumber
    participant U as User Client
    participant Op as Admin Operator
    participant KC as KesyController
    participant MR as MintRequestService
    participant DB as PostgreSQL
    participant PC as PaymentConfirmationService
    participant WH as PaymentWebhookController
    participant AC as AdminMintController
    participant WF as MintWorkflowService
    participant EX as MintExecutionService
    participant TX as MintExecutionTransactions
    participant SDK as AdminMintService

    U->>KC: POST /api/kesy/mint (amountKes, walletId, Idempotency-Key)
    KC->>MR: requestMintWithResult(userId, request, key)
    MR->>DB: Lock user row, verify KYC VERIFIED + wallet ACTIVE on network
    alt Existing key with same request hash
        MR->>DB: Load mint by (user_id, client_idempotency_key)
        MR-->>KC: MintSubmissionResult(created=false)
        KC-->>U: HTTP 200 MintResponse(current status, transactionId=null)
    else New request (key payload mismatch -> 409)
        MR->>DB: Save mint, transition PAYMENT_PENDING, paymentReference, audit + outbox; commit
        MR-->>KC: MintSubmissionResult(created=true)
        KC-->>U: HTTP 201 MintResponse(PAYMENT_PENDING, paymentReference, paymentExpiresAt)
    end

    alt Provider webhook confirmation (HMAC X-Payment-Signature)
        WH->>WH: Verify HMAC-SHA256(rawBody) (503 if secret blank, 401 if bad sig); require non-blank paymentReference (else 400)
        WH->>PC: confirmProviderPaymentById / ByReference (body paymentReference always passed)
    else Manual finance confirmation (role ADMIN at URL and method)
        Op->>AC: POST /api/admin/mints/{mintId}/payments/confirm
        AC->>PC: confirmPayment(mintId, adminId, ConfirmMintPaymentRequest)
    end
    PC->>DB: Lock mint; check replay amount/ref match or exact paymentReference, paidAmountKes and unique providerReceipt
    alt Payment verified (or exact replay no-op)
        PC->>DB: Store provider_receipt, paid_amount_kes, PAYMENT_CONFIRMED + audit + outbox; commit
        PC-->>AC: MintWorkflowResponse(PAYMENT_CONFIRMED)
    else Conflicting replay payload on recorded receipt
        PC-->>AC: HTTP 409 CONFLICT (original confirmed payment unchanged)
    else Amount/reference mismatch or duplicate receipt on another mint
        PC->>DB: Transition RECONCILIATION_REQUIRED without setting provider_receipt; commit
        PC-->>AC: HTTP 200 MintWorkflowResponse(status=RECONCILIATION_REQUIRED)
    end

    Op->>AC: POST /api/admin/mints/{mintId}/approve (URL + method roles ADMIN or MINT_APPROVER)
    AC->>WF: approve(mintId, approverId, request)
    WF->>DB: Lock mint, require PAYMENT_CONFIRMED + receipt + wallet check, set approverId/approvedAt, status APPROVED; commit
    WF-->>AC: 200 MintWorkflowResponse(status=APPROVED)

    Op->>AC: POST /api/admin/mints/{mintId}/execute (URL + method roles ADMIN or MINT_EXECUTOR)
    AC->>EX: execute(mintId, executorId, expectedVersion)
    EX->>TX: claimNextStep (TX 1: lock mint, check four-eyes 403 FIRST, then MINT approverId/approvedAt/receipt guards 409, wallet check, persist attempt IN_FLIGHT stable key, MINT_SUBMITTED; commit)
    TX-->>EX: ClaimResult(shouldExecute=true, AttemptWork)
    EX->>SDK: mint(tokensAmount, idempotencyKey) outside DB TX (POST SDK /api/mint)
    SDK-->>EX: raw JSON or 4xx / 5xx / timeout
    EX->>TX: recordHttpOutcome / recordDefinitiveRejection / recordUnknownOutcome (outcome TX)
    alt Explicit CONFIRMED status + explicit txId field + reported amount == tokensAmount
        TX->>DB: tokensMinted = reportedAmount (scale 8), mintTransactionId, MINT_CONFIRMED, attempt SUCCEEDED; commit
    else Confirmed status + txId but amount missing
        TX->>DB: Record mintTransactionId evidence, attempt UNKNOWN (MINTED_AMOUNT_UNVERIFIED), mint RECONCILIATION_REQUIRED; commit
    else Missing/unrecognized status, timeout/5xx, missing txId
        TX->>DB: Attempt UNKNOWN (MISSING_SDK_STATUS / UNRECOGNIZED_SDK_STATUS / MISSING_TRANSACTION_ID / safe error); mint stays MINT_SUBMITTED, never FAILED; commit
    end
    Note over TX,DB: Scheduler escalation after unknown-outcome-timeout (unknown or SDK PENDING past timeout) moves mint to RECONCILIATION_REQUIRED, never directly FAILED.

    Op->>AC: POST /api/admin/mints/{mintId}/execute for TRANSFER leg (status MINT_CONFIRMED)
    AC->>EX: execute(mintId, executorId, expectedVersion)
    EX->>TX: claimNextStep (four-eyes, verify tokensMinted == tokensAmount, destination from DB wallet, TRANSFER_SUBMITTED + attempt committed)
    EX->>SDK: transfer(tokensAmount, dbWalletAddress, key) outside DB TX (POST SDK /api/token/transfer)
    EX->>TX: recordHttpOutcome with explicit CONFIRMED status and explicit txId
    TX->>DB: Set transferTransactionId, completedAt, restrictionEndDate (+45 days), COMPLETED, attempt SUCCEEDED; commit
    AC-->>Op: HTTP 200 MintWorkflowResponse
```

Manual resolution of a `RECONCILIATION_REQUIRED` hold uses `POST /api/admin/mints/{mintId}/reconcile` (`ADMIN`), whose only allowed target statuses are `PAYMENT_PENDING`, `PAYMENT_CONFIRMED`, `MINT_CONFIRMED`, `COMPLETED`, and `FAILED`, each guarded by stored/verified evidence (see [Admin mint endpoints](api-reference.md#admin-mint-endpoints)).

## Architecture decisions and threat model

Supporting design and risk records in this repository:

- ADR 0001 — Payment-gated mint state machine with four-eyes execution: [`docs/adr/0001-payment-gated-mint-state-machine.md`](../docs/adr/0001-payment-gated-mint-state-machine.md)
- ADR 0002 — Idempotent execution and reconciliation under ambiguity: [`docs/adr/0002-idempotent-execution-and-reconciliation.md`](../docs/adr/0002-idempotent-execution-and-reconciliation.md)
- ADR 0003 — Cookie session contract, refresh families, and purpose-bound OTPs: [`docs/adr/0003-browser-session-and-otp-security.md`](../docs/adr/0003-browser-session-and-otp-security.md)
- ADR 0004 — KYC case aggregate, private documents, and transactional outbox: [`docs/adr/0004-kyc-aggregate-storage-and-outbox.md`](../docs/adr/0004-kyc-aggregate-storage-and-outbox.md)
- ADR 0005 — PostgreSQL-owned schema, Flyway migrations, and test environment: [`docs/adr/0005-postgresql-flyway-and-validation.md`](../docs/adr/0005-postgresql-flyway-and-validation.md)
- Threat model — trust boundaries, adversary table, residual operational risks: [`docs/threat-model.md`](../docs/threat-model.md)

Architecture diagrams and schema tables are maintained in `architecture/*.md` and the Mermaid diagrams in this README.

## Resume summary

> Hardened a Java 21 and Spring Boot stablecoin issuance backend with a payment-gated mint state machine, idempotent blockchain operations, verified wallet ownership, atomic refresh-token rotation, PostgreSQL migrations, transactional notifications, and concurrency and failure-path testing using Testcontainers.

Supporting evidence available directly in this repository:

- System and sequence/state diagrams in `README.md` and `architecture/`, plus five ADRs and `docs/threat-model.md`.
- Payment-gated 11-state `MintStateMachine`, `UNIQUE(mint_id, step)` and deterministic `kesy-mint-{mintId}` / `kesy-transfer-{mintId}` keys persisted before HTTP in `mint_execution_attempts`, append-only DB-trigger-protected audit tables, and four-eyes checks (`approverId != executorId`).
- Single-use signed wallet challenge verification against Hedera `PublicKey.verify` and Mirror Node account key lookup (`WalletVerificationService`, `HederaMirrorNodeAccountVerifier`), with `WalletStatus` `ACTIVE` enforcement before minting.
- Hashed opaque refresh-token rotation with family replay revocation committed before returning 401, purpose-bound peppered HMAC OTPs, HttpOnly cookie sessions and CSRF.
- Transactional `notification_outbox` with AES-GCM temporary OTP payload wiped on send, `FOR UPDATE SKIP LOCKED` claiming, and exponential backoff.
- Flyway migrations V1–V7, Hibernate `validate`, real PostgreSQL `postgres:16-alpine` Testcontainers integration and race-condition tests (`MintConcurrencyIntegrationTest`, `AuthPersistenceIntegrationTest`, `WalletConcurrencyIntegrationTest`, `KycAggregateIntegrationTest`), and CI `verify`, startup smoke, and security scanning workflows. No load-test benchmarks or unverified coverage percentages are claimed.
