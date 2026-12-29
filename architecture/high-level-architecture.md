# High-Level Architecture

## System context

The NHX KESY backend is a stateless Java 21 / Spring Boot 4.1.3 application (`com.javaguy.nhx.NhxkesyApplication`). Browser SPAs, mobile clients, and admin operator clients call a single REST API over HTTPS. Sessions use `HttpOnly` cookies (or `Authorization: Bearer` JWT headers for non-browser clients) with CSRF protection on cookie-authenticated state-changing requests.

PostgreSQL 16 is the system of record for users, sessions, wallet ownership challenges, KYC cases and submission metadata, mint requests, execution attempts, audit trails, and the transactional notification outbox. KYC document bytes live outside PostgreSQL in local filesystem storage (`dev`, `local`, `test`) or Azure Blob Storage (`prod`). External token minting and transfers are delegated to a separate HTTP SDK service; Hedera wallet key ownership is verified against the Hedera Mirror Node API.

## Layered component diagram

```mermaid
flowchart TB
    subgraph Clients["Clients"]
        Browser["Browser SPA"]
        Mobile["Mobile / API client"]
        Staff["Admin / Reviewer Operator"]
    end

    subgraph Edge["Servlet Filter Chain (before DispatcherServlet)"]
        TF["TraceIdFilter (MDC traceId, X-Trace-Id)"]
        SC["SecurityConfig filter chain: CSRF, CORS, ExceptionTranslation"]
        JF["JwtAuthenticationFilter"]
        TF --> SC --> JF
    end

    Browser --> Edge
    Mobile --> Edge
    Staff --> Edge

    subgraph Web["Web Controllers (src/main/java/com/javaguy/nhx/controller)"]
        AuthC["AuthController (/api/auth)"]
        UserC["UserController (/api/user)"]
        WalletC["WalletController (/api/wallet)"]
        KycC["KycController (/api/kyc)"]
        AdminKycC["AdminKycController (/api/admin/kyc)"]
        KesyC["KesyController (/api/kesy)"]
        AdminMintC["AdminMintController (/api/admin/mints)"]
        AdminUserC["AdminUserController (/api/admin/users)"]
        NlC["NewsletterController (/api/newsletter)"]
        WebhookC["PaymentWebhookController (/api/webhooks/payments)"]
    end

    JF --> AuthC
    JF --> UserC
    JF --> WalletC
    JF --> KycC
    JF --> AdminKycC
    JF --> KesyC
    JF --> AdminMintC
    JF --> AdminUserC
    JF --> NlC
    JF --> WebhookC

    subgraph Domain["Application Services and Domain Logic"]
        AuthS["AuthService"]
        OtpS["OtpService"]
        RL["RateLimitService"]
        UserS["UserService"]
        WalletS["WalletVerificationService"]
        KycS["KycService"]
        KycP["KycSubmissionPersistence"]
        KycRev["KycReviewService"]
        KycF["KycFileService"]
        KycV["KycDocumentValidator"]
        MScan["MalwareScanner port (KycScannerConfig guard)"]
        KCS["KycStorageCleanupService"]
        MR["MintRequestService"]
        MW["MintWorkflowService"]
        ME["MintExecutionService"]
        MT["MintExecutionTransactions"]
        PC["PaymentConfirmationService"]
        MS["MintStateMachine"]
        MA["MintAuditService"]
        SDKC["AdminMintService (HTTP client)"]
        NL["NewsletterService"]
        OBS["NotificationOutboxService"]
        UTS["UnsignedTransactionService (optional, unwired to endpoints)"]
    end

    AuthC --> AuthS
    AuthS --> OtpS
    AuthS --> RL
    AdminUserC --> AuthS
    UserC --> UserS
    UserC --> MR
    WalletC --> WalletS
    WalletC --> UserS
    KycC --> KycS
    KycC --> KycF
    AdminKycC --> KycRev
    AdminKycC --> KycF
    KycS --> KycV
    KycV --> MScan
    KycS --> KCS
    KycS --> KycP
    KesyC --> MR
    AdminMintC --> MW
    AdminMintC --> ME
    AdminMintC --> PC
    WebhookC --> PC
    NlC --> NL
    ME --> MT
    MW --> MS
    ME --> SDKC

    subgraph Persistence["Repositories and Transactions"]
        URep["UserRepository / OtpRepository / RefreshTokenRepository / RevokedAccessTokenRepository"]
        WRep["WalletRepository / WalletChallengeRepository"]
        KRep["KycCaseRepository / KycDocumentRepository / KycAuditEventRepository / KycStorageCleanupTaskRepository"]
        MRep["MintRepository / MintAuditEventRepository / MintExecutionAttemptRepository"]
        NRep["NewsletterSubscriberRepository"]
        OBR["NotificationOutboxRepository"]
        UTSRep["OutboxRelayTransactions"]
    end

    AuthS --> URep
    AuthS --> OBS
    OtpS --> OBS
    OtpS --> URep
    KycS --> KRep
    KycP --> KRep
    KycRev --> KRep
    KycF --> KRep
    KCS --> KRep
    WalletS --> WRep
    MR --> MRep
    MW --> MRep
    MT --> MRep
    PC --> MRep
    MA --> MRep
    NL --> NRep
    OBS --> OBR

    URep --> PG[("PostgreSQL 16 (Flyway V1-V7, 15 tables, Hibernate validate)")]
    WRep --> PG
    KRep --> PG
    MRep --> PG
    NRep --> PG
    OBR --> PG

    KycS --> DS["DocumentStorageService"]
    KycF --> DS
    DS --> LocalFS["LocalFileStorageService (profiles dev, local, test)"]
    DS --> AzureBS["AzureBlobStorageService (profile prod)"]
    AzureBS --> Blob[("Azure Blob Storage (private container)")]

    WalletS --> OAV["OnChainAccountVerifier"]
    OAV --> MirrorV["HederaMirrorNodeAccountVerifier"]
    MirrorV --> MirrorHTTP["Hedera Mirror Node GET /api/v1/accounts/{accountId}"]

    SDKC --> TokenSDK["External Token Issuance HTTP SDK (/api/mint, /api/token/transfer, status-path)"]
    UTS --> MultisigAPI["Multisig API POST /api/transactions (not called by current controllers)"]

    subgraph Async["Scheduled / Out-of-Band Workers"]
        OBRelay["NotificationOutboxRelay + OutboxEmailSender + OutboxRelayTransactions"]
        Sched["MintReconciliationScheduler (when app.mint.reconciliation-enabled=true)"]
        KCSched["KycStorageCleanupScheduler (when app.kyc.cleanup-enabled=true)"]
        JtiClean["RevokedAccessTokenCleaner"]
    end

    OBR --> OBRelay
    OBRelay --> OBR
    OBRelay --> SMTP["SMTP Server / MailHog (JavaMailSender + Thymeleaf)"]
    Sched --> SDKC
    Sched --> PC
    Sched --> PG
    KCSched --> KCS
    KCS --> DS
    JtiClean --> PG

    Edge --> GE["GlobalExceptionHandler (@RestControllerAdvice)"]
    Web --> GE
    GE --> PW["ProblemDetailWriter (application/problem+json)"]
```

## Controller and service mapping

All ten live REST controllers:

| Controller | Base path | Primary collaborators |
|---|---|---|
| `AuthController` | `/api/auth` | `AuthService`, `JwtTokenProvider` (cookie generation only in controller; token creation/refresh state in `AuthService`) |
| `UserController` | `/api/user` | `UserService`, `MintRequestService` |
| `WalletController` | `/api/wallet` | `WalletVerificationService` (Hedera signature verify outside TX, `OnChainAccountVerifier` Mirror Node HTTP outside TX, short `TransactionTemplate` activation), `UserService` (listing) |
| `KycController` | `/api/kyc` | `KycService` (uses `KycDocumentValidator` and `KycStorageCleanupService` on failures), `KycFileService` |
| `AdminKycController` | `/api/admin/kyc` | `KycReviewService`, `KycFileService` |
| `KesyController` | `/api/kesy` | `MintRequestService` |
| `AdminMintController` | `/api/admin/mints` | `MintWorkflowService`, `PaymentConfirmationService`, `MintExecutionService` |
| `AdminUserController` | `/api/admin/users` | `AuthService` |
| `NewsletterController` | `/api/newsletter` | `NewsletterService` |
| `PaymentWebhookController` | `/api/webhooks/payments` | `PaymentConfirmationService`, `MintProperties`, Jackson `ObjectMapper` |

Generic unlinked mint/transfer admin endpoints and arbitrary mint-status PATCH endpoints were removed. Mint execution can only move through persisted `Mint` records via `MintRequestService`, `PaymentConfirmationService`, `MintWorkflowService`, and `MintExecutionService`.

## Role model and authorization matrix

`UserRole` enum values and their `GrantedAuthority` strings (from `UserRole.getAuthorities()`, also converted by Spring's `hasRole`/`hasAnyRole`):

| `UserRole` enum | Authority granted | Typical principal |
|---|---|---|
| `INSTITUTIONAL_USER` | `ROLE_INSTITUTIONAL_USER` | Default role assigned by `AuthService.signup` |
| `MINT_APPROVER` | `ROLE_MINT_APPROVER` | Operator who confirms/approves or rejects payment-confirmed mints |
| `MINT_EXECUTOR` | `ROLE_MINT_EXECUTOR` | Operator who runs `/execute` (cannot be the approver) |
| `KYC_REVIEWER` | `ROLE_KYC_REVIEWER` | Staff reviewing KYC cases |
| `ADMIN` | `ROLE_ADMIN` | Full administrative access, payment confirmation, reconciliation, user enablement |

### Security rules by route group

`SecurityConfig` URL-level `authorizeHttpRequests` rules (ordered, first match wins) and controller `@PreAuthorize` rules combine — **both must pass**. Specific `/api/admin/...` subtree matchers are declared **before** the broad `/api/admin/**` rule:

| Route group | URL rule in `SecurityConfig` (order) | Method-level `@PreAuthorize` (where present) | Effective roles and where denial happens |
|---|---|---|---|
| `POST /api/auth/signup`, `/login`, `/verify-otp`, `/forgot-password`, `/reset-password`, `/resend-otp`; `GET /api/auth/csrf` | `permitAll` (also CSRF-ignored for the POSTs listed) | None | Public |
| `POST /api/auth/refresh`, `POST /api/auth/logout` | `permitAll` URL rule, **CSRF enforced** | None (`refresh` reads `refreshToken` cookie; `logout` uses optional cookies/tokens) | Public with CSRF; `/refresh` additionally requires a valid refresh cookie |
| `POST /api/newsletter/subscribe` | `permitAll`, CSRF ignored | None | Public (returns 200 empty body) |
| `POST /api/webhooks/payments/mint` | `permitAll`, CSRF ignored | None — HMAC-SHA256 `X-Payment-Signature` check in controller plus non-blank `paymentReference`, `providerReceipt`, `paidAmountKes` checks | Possession of `PAYMENT_WEBHOOK_SECRET` (`400` if required body fields missing after HMAC) |
| `/api/user/**` (`details`, root `POST`/`GET`, `mints`) | Authenticated (falls through to `anyRequest().authenticated()`) | `isAuthenticated()` | Any authenticated, enabled user with matching `token_version` |
| `/api/wallet/**` (`challenge`, `verify`, `list`) | Authenticated | `isAuthenticated()` | Any authenticated user; `challenge` AND `verify` also check user `enabled` and KYC `VERIFIED` in service (verify checks twice: before mirror HTTP and in activation TX) |
| `/api/kyc/**` (`initiate`, `submit`, `status`, owner file `content`) | Authenticated | `isAuthenticated()` (file access also enforces document ownership -> 404; `initiate`/`submit` check account enabled) | Any authenticated user for own data (initiate/submit require enabled account) |
| `GET /api/kesy/mint/{requestId}`, `POST /api/kesy/mint` | Authenticated | `isAuthenticated()` (mint creation also checks `enabled` + KYC `VERIFIED` + verified wallet on network) | Any authenticated user for own mints |
| `/api/admin/users/**` | `hasRole("ADMIN")` (declared right after permitAll block, before broad `/api/admin/**`) | `PATCH /api/admin/users/{userId}/enabled`: `hasRole('ADMIN')` | `ADMIN` only; non-admin denied in URL filter chain (`AccessDeniedHandler` -> `403 FORBIDDEN`, detail `"Access is denied"`) |
| `/api/admin/kyc/**` | `hasAnyRole("ADMIN", "KYC_REVIEWER")` | `hasAnyRole('ADMIN','KYC_REVIEWER')` on all 4 methods (`GET` list, `PATCH /{kycId}/status`, `GET /files/{documentId}/content`, `POST /files/{documentId}/download-url`) | `ADMIN`, `KYC_REVIEWER` only; mint roles denied at URL filter chain (`403`) |
| `/api/admin/mints/*/reconcile` and `/api/admin/mints/*/payments/confirm` | `hasRole("ADMIN")` | `reconcile`: `hasRole('ADMIN')` (controller and `MintWorkflowService`); `payments/confirm`: `hasAnyRole('ADMIN')` | `ADMIN` only; non-admin staff denied at URL filter chain (`403` detail `"Access is denied"`) |
| `/api/admin/mints/*/approve` and `/api/admin/mints/*/reject` | `hasAnyRole("ADMIN", "MINT_APPROVER")` | `hasAnyRole('ADMIN','MINT_APPROVER')` | `ADMIN`, `MINT_APPROVER`; others denied at URL filter chain |
| `/api/admin/mints/*/execute` | `hasAnyRole("ADMIN", "MINT_EXECUTOR")` | `hasAnyRole('ADMIN','MINT_EXECUTOR')` | `ADMIN`, `MINT_EXECUTOR` at URL and method; then service four-eyes (`executorId != approverId` -> `403 ForbiddenException` inside MVC) |
| Remaining `/api/admin/**` — notably `GET /api/admin/mints`, `GET /{mintId}/audit-events`, `GET /{mintId}/execution-attempts` | Broad rule: `hasAnyRole("ADMIN", "MINT_APPROVER", "MINT_EXECUTOR", "KYC_REVIEWER")` | `hasAnyRole('ADMIN','MINT_APPROVER','MINT_EXECUTOR')` on these three GET endpoints | `KYC_REVIEWER` **passes broad URL filter** and is denied by method security inside DispatcherServlet (`GlobalExceptionHandler` -> `403` `FORBIDDEN`, detail `"You do not have permission to access this resource"`). Three mint roles allowed. |
| `GET /actuator/health`, `/actuator/health/**`, `/actuator/info` | `permitAll` | Framework endpoint | Public |
| Other `/actuator/**` (`/actuator/metrics`, `/actuator/prometheus`, etc.) | `hasRole("ADMIN")` | Framework endpoint | `ADMIN` only |
| `/v3/api-docs/**`, `/swagger-ui/**`, `/swagger-ui.html`, `/favicon.ico`, `/webjars/**`, `/error` | `permitAll` | Framework endpoints | Public |

Note: Spring `/**` matchers such as `/api/admin/kyc/**` and `/api/admin/users/**` match both the base prefix and subpaths; the actual controllers only map `/api/admin/kyc` (exact) plus subpaths, `/api/admin/users/{userId}/enabled`, and `/api/admin/mints` plus subpaths.

## Roles and cross-cutting architecture invariants

- **Authentication filter path (`JwtAuthenticationFilter`):** checks `Authorization: Bearer` first, then `accessToken` cookie. Calls `JwtTokenProvider.parseAccessToken` and `CustomUserDetailsService.loadUserById`, then verifies `enabled`, `ver` (`token_version`), and `jti` absence in `RevokedAccessTokenRepository`. It does not use `AuthenticationManager` and does not manage `RefreshTokenRepository` (refresh token persistence and rotation live in `AuthService`). Invalid tokens clear the security context and continue the chain; protected routes then hit `AuthenticationEntryPoint` which writes `401 application/problem+json` via `ProblemDetailWriter`.
- **Concurrency control:** command methods lock mutable aggregates with `PESSIMISTIC_WRITE` (`User` row lock in mint creation and KYC submit/initiate, `Mint` row lock via `MintRepository.findByIdForUpdate`, `KycCase` row lock, wallet challenge lock `findByIdForUpdate` inside activation TX, `RefreshToken` row lock via `findByTokenHash`, `Otp` row lock on consume). JPA `@Version` exists on `Mint`, `MintExecutionAttempt`, `KycCase`, `KycDocument`, `Wallet`, and `NotificationOutbox`. Optimistic lock exceptions map to `409` `CONCURRENT_MODIFICATION`; explicit `expectedVersion` mismatches in services throw `409` `CONFLICT`. `WalletChallenge` and `KycStorageCleanupTask` do not have `@Version` (wallet challenge relies on `consumed_at` under row lock; cleanup tasks rely on idempotent storage deletes).
- **Transactions never span external calls:**
  - Mint HTTP calls run in `MintExecutionService` outside transactions between `MintExecutionTransactions` claim and outcome transactions; money-moving POSTs have no Resilience4j retry.
  - KYC file uploads run in `KycService.submitDocuments` (not `@Transactional`) before the short `KycSubmissionPersistence.persistSubmission` transaction. If upload or persistence fails, compensation deletes run outside a business TX, and any failed `delete(key)` calls are persisted as durable rows in `kyc_storage_cleanup_tasks` by `KycStorageCleanupService.recordFailedDeletes` (own committed TX) for `KycStorageCleanupScheduler` retry. Persistence exceptions are rethrown unchanged after compensation so HTTP status reflects the real failure (409/400 integrity, 409 optimistic lock, `BaseException` status, or 500 generic).
  - Wallet `verifyChallenge` is not `@Transactional`: initial state/user/KYC checks, signature verification, and Mirror Node `OnChainAccountVerifier.verifyAccountKey` HTTP all run **outside** DB transactions or row locks. Only after mirror verification succeeds does a short `TransactionTemplate` block lock the challenge (`findByIdForUpdate`), re-check owner/unconsumed/unexpired and user `enabled`/KYC `VERIFIED`, upsert wallet `ACTIVE` verified, and set `consumedAt`. Mirror HTTP is never inside a DB transaction.
  - SMTP delivery runs in `OutboxEmailSender` outside DB transactions; `OutboxRelayTransactions` wraps only claim, mark-sent, and mark-failure DB updates. KYC cleanup object deletes also run outside transactions (`processBatch` fetches due refs in a short read TX, deletes storage outside TX, removes task row in a short write TX).
- **Startup fail-fast configuration guards:**
  - `KycScannerConfig`: `MalwareScanner` is a port; fallback `PassThroughMalwareScanner` (no AV scanning) is created via `@ConditionalOnMissingBean` only when allowed. If `prod` is an active profile and `app.kyc.allow-unscanned` (`ALLOW_UNSCANNED_KYC`, default `false`) is `false`, startup fails with `IllegalStateException`. Register a real ClamAV/Defender `MalwareScanner` bean in prod unless explicitly accepting unscanned uploads via `app.kyc.allow-unscanned=true`.
  - `HederaMirrorNodeAccountVerifier` constructor resolves mirror network from non-blank `app.wallet.mirror-network` (`WalletAddressNormalizer.normalizeNetwork`) else URL name inference, and throws `IllegalArgumentException` if neither yields a network.
  - `OtpProperties`: non-blank `hash-pepper` shorter than 32 chars throws `IllegalArgumentException` (null/blank falls back to local default — do not leave blank in prod). `JwtTokenProvider.init` requires `JWT_SECRET` >= 32 UTF-8 bytes. In `prod`, `OtpPepperProdGuard` (`@Profile("prod")`) additionally fails startup if the pepper is blank or equals the local dev default (`OtpPepperProdGuardTest`).
- **Persistence, Flyway and audit:** Flyway V1–V7 creates 15 application tables; `ddl-auto: validate` everywhere and `open-in-view: false` (repositories use `EntityGraph`/join fetch for lazy associations read in lists). `MintAuditEvent` is Hibernate `@Immutable` with a repository interface exposing only `save` and queries; both `mint_audit_events` and `kyc_audit_events` have PostgreSQL `BEFORE UPDATE OR DELETE` triggers rejecting mutation, and `KycAuditEventRepository` likewise exposes only `save` and reads. `KycDocument` rows are immutable attempt snapshots retained on resubmission (`SUPERSEDED`), and `kyc_storage_cleanup_tasks` only cleans storage keys from failed submissions/compensation — it never deletes committed `kyc_documents` rows or their referenced blobs.
- **Schedulers and mail health:** four scheduled workers exist in `NhxkesyApplication` (`@EnableScheduling`):
  - `NotificationOutboxRelay` (`app.outbox.enabled`, default `true`, interval `app.outbox.poll-interval` default `5s`) — SMTP via transactional outbox.
  - `RevokedAccessTokenCleaner` (`app.auth.cleanup-enabled` default true, interval `app.auth.cleanup-interval-ms` default `3600000` ms) — purges expired access-token denylist `jti` rows.
  - `MintReconciliationScheduler` (`app.mint.reconciliation-enabled` default `false`, `true` in prod, interval `30s`) — status polling, unknown and `PENDING` timeout escalation (`EXECUTION_OUTCOME_UNKNOWN_TIMEOUT`, `EXECUTION_PENDING_TIMEOUT`), optional safe retry when `sdk.idempotency-guaranteed=true` with lease `max(backoff, readTimeout+5s)`, and payment-window expiry.
  - `KycStorageCleanupScheduler` (`app.kyc.cleanup-enabled` default `true`, `false` in `test`, interval `app.kyc.cleanup-interval` default `60s`) — durable retry of failed KYC compensation deletes with backoff `min(3600, 30 * 2^min(attempts, 7))` seconds.
  `management.health.mail.enabled: false` disables the mail health indicator so an SMTP outage cannot fail public `/actuator/health` probes.

## Trust boundaries

1. **Public Internet / browser origin -> API filter chain:** TLS is terminated at the external ingress/reverse proxy (`server.forward-headers-strategy: framework`). CSRF (exempt only for 8 listed matchers), CORS from `app.cors.allowed-origins` (`CorsProperties`, `CORS_ALLOWED_ORIGINS` comma-separated — default/prod only `https://www.nhx.finance`, `https://nhx.finance`, `https://admin.nhx.finance`, `dev` adds `http://localhost:3000`, `exposedHeaders` `X-Trace-Id`, `allowCredentials=true`), JWT verification, and HMAC webhook verification sit on this boundary. Rate limiting is partially per-JVM Caffeine (`RateLimitService` login/IP/public-flow counters, wallet failed-signature counters) and partially PostgreSQL-backed (OTP cooldown/hourly counts, wallet hourly challenge counts).
2. **Application -> PostgreSQL:** parameterized JPA queries and `JdbcTemplate` gauge SQL only. Database roles should have least privilege on audit tables (triggers protect rows even against updates, and application DB user should not have DDL/drop privileges in normal runtime). `document_number` and other KYC PII are plaintext columns — disk/volume encryption and network/database ACLs are required operationally. Migrations run via Flyway V1–V7 (including durable cleanup table `kyc_storage_cleanup_tasks` in V7); legacy V1 databases baseline at 1 and apply V2–V7 (tested by `LegacyMigrationIntegrationTest`).
3. **Application -> KYC object storage and malware boundary:** local disk (`./target/kyc-storage` default, owner-only temp file permissions and path containment checks) vs Azure Blob Storage (private container, shared-key credential in `STORAGE_ACCOUNT_KEY`, immutable `If-None-Match: *` uploads, read-only SAS default `2m` capped at `5m`). Storage paths and SAS query strings never appear in list DTOs, routine logs, or problem `instance` fields. Orphan blobs from failed compensation deletes are tracked in `kyc_storage_cleanup_tasks` and retried by a background scheduler. Malware scanning is an integration port: `prod` refuses to start on the non-scanning pass-through fallback without explicit `ALLOW_UNSCANNED_KYC=true` risk opt-in; built-in AV scanning is not claimed.
4. **Application -> Hedera Mirror Node:** read-only HTTP GET of account keys outside DB transactions/locks. Enforced mirror network from `app.wallet.mirror-network` (`HEDERA_MIRROR_NETWORK`) must equal requested wallet network (`WalletMismatchException` on mismatch); mirror response `account` field (when present as non-blank string) must normalize to requested address; on-chain single public key curve and raw bytes must equal signer key. Availability failure (5xx, 429, unreachable) maps to `503` and does not activate a wallet. Wallet activation commits only in a short subsequent TX that re-checks challenge freshness and user enabled/KYC `VERIFIED`.
5. **Application -> External Token SDK:** money-moving POSTs cross this boundary with deterministic idempotency keys (`kesy-mint-{mintId}`, `kesy-transfer-{mintId}`) persisted before HTTP. Confirmation is fail-closed: explicit known `status` (`CONFIRMED`/`COMPLETED`/`SUCCESS`/`SUCCEEDED`, or pending/failed sets) and explicit chain txId field (`transactionId`, `transaction_id`, `hash`, `txHash`, `transactionHash` — no generic `id`) are required, and MINT confirmation requires a reported token amount matching `tokensAmount` (else `MINTED_AMOUNT_UNVERIFIED` hold with txId evidence recorded). Missing/unrecognized status marks attempt `UNKNOWN` (`MISSING_SDK_STATUS` / `UNRECOGNIZED_SDK_STATUS` when txId present, or `MISSING_TRANSACTION_ID` when txId absent) and keeps mint in `*_SUBMITTED`. Default `sdk.idempotency-guaranteed=false` disables blind re-POST on `NOT_FOUND`. **SDK field names, status strings, amount field, and `sdk.status-path` endpoint contract must be confirmed against the deployed SDK before production cutover.**
6. **Application -> SMTP relay:** asynchronous delivery via transactional outbox. SMTP has no exactly-once delivery guarantee; deterministic `Message-ID` (`<outbox-{id}@nhx.finance>`) supports downstream deduplication where supported. SMTP outages are absorbed by outbox retry/`DEAD` state and do not fail `/actuator/health` because mail health indicator is disabled (`management.health.mail.enabled: false`).
7. **Application -> Multisig API (`UnsignedTransactionService`):** currently an **unwired optional boundary** — the service bean can call `POST {multisig.api.url}/api/transactions` with `Origin` and `X-Request-ID` headers, but no controller or active mint flow invokes it. `multisig.api.url` defaults to `http://localhost:8082` from `application.yml` (`MULTISIG_API_URL` not required with no default). Do not assume multisig signing is part of the current mint execution path.
