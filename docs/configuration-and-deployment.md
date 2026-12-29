# Configuration, migrations, and operations

Profiles, JWT/cookie and application settings, Flyway migration and baseline behavior, Docker, CI, and manual Azure deployment. [Back to README](../README.md) · [API reference](api-reference.md)

## Profiles and configuration

| Profile | Activation | Datasource and storage | Notable settings |
|---|---|---|---|
| default / `dev` | `spring.profiles.default: dev` in `application.yml` | Compose Postgres `localhost:5433`, `nhxuser`/`nhxpass`/`nhxserver`; `LocalFileStorageService` in `./target/kyc-storage` | SMTP MailHog `localhost:1025` without auth/STARTTLS; `jwt.cookie-secure` from `COOKIE_SECURE` default `false`; `app.mint.network` default `hedera-testnet`; `app.mint.reconciliation-enabled: false`; `app.outbox.enabled: true`; `app.wallet.mirror-node-url` default `https://testnet.mirrornode.hedera.com` with `app.wallet.mirror-network` default `hedera-testnet`; `app.kyc.allow-unscanned` default `false` (non-prod so pass-through allowed without opt-in); `app.kyc.cleanup-enabled: true`; CORS from `application-dev.yml` adds `http://localhost:3000` to the three HTTPS origins. |
| `local` (name only) | Only if explicitly requested | `LocalFileStorageService` bean matches, but there is no `application-local.yml` | Inherits `application.yml` alone; without external datasource properties it is not a turnkey local run profile. Prefer default `dev`. |
| `test` | Selected by `@ActiveProfiles("test")` in `BaseIntegrationTest` (and used by test configs) | Tests extending `BaseIntegrationTest` use Testcontainers PostgreSQL via `@ServiceConnection` (the `application-test.yml` placeholder URL is overridden by the container connection) | `application-test.yml` sets `cookie-secure: false`, local KYC dir `./target/test-kyc-storage`, `app.outbox.enabled: false`, `app.mint.reconciliation-enabled: false`, `app.kyc.cleanup-enabled: false`, `app.auth.cleanup-enabled: false`, `app.wallet.mirror-network: hedera-testnet`, mirror/SDK URLs pointing at `http://localhost:1` (tests stub HTTP boundaries). `KycAggregateIntegrationTest` tests KYC persistence/outbox directly. |
| `prod` | `SPRING_PROFILES_ACTIVE=prod` (Docker image default) | PostgreSQL URL `jdbc:postgresql://${DB_HOST}:${DB_PORT}/${DB_NAME}`; `AzureBlobStorageService` and `AzureBlobConfig` active (`@Profile("prod")`) | `ddl-auto: validate` (Hibernate never creates tables); `jwt.secret` from required `${JWT_SECRET}`, `jwt.cookie-secure: true`; SMTP auth and required STARTTLS (`MAIL_HOST` default `smtp.gmail.com`, `MAIL_PORT` default `587`); `app.mint.network` default `hedera-mainnet`, `reconciliation-enabled: true`; `app.wallet.mirror-node-url` default `https://mainnet-public.mirrornode.hedera.com` with `app.wallet.mirror-network: ${HEDERA_MIRROR_NETWORK:hedera-mainnet}`; `app.kyc.allow-unscanned` default `false` — startup **fails fast** without a real `MalwareScanner` bean unless explicitly opted in; `app.kyc.cleanup-enabled: true` (inherited from `application.yml`); `outbox.enabled: true`; `management.health.mail.enabled: false`. |

### JWT and session cookies

`JwtConfig` binds `jwt.access-token-expiry` and `jwt.refresh-token-expiry` as `java.time.Duration` with `@DurationUnit(ChronoUnit.MILLIS)`. Plain numeric environment values are interpreted as **milliseconds** (legacy numeric values keep binding); ISO/duration strings such as `15m`, `PT15M`, `7d`, or `P7D` are recommended (`ACCESS_TOKEN_EXPIRY` default `15m`, `REFRESH_TOKEN_EXPIRY` default `7d`).

| Setting | Property / env var | Default (`dev`) | Production (`application-prod.yml`) |
|---|---|---|---|
| Signing secret (HS256) | `jwt.secret` / `JWT_SECRET` | `local-dev-jwt-secret-key-at-least-32-bytes-long` (32+ bytes) | `${JWT_SECRET}` required; `JwtTokenProvider` refuses startup if UTF-8 bytes < 32 |
| Access token lifetime | `jwt.access-token-expiry` / `ACCESS_TOKEN_EXPIRY` | `15m` | `15m` |
| Refresh token lifetime | `jwt.refresh-token-expiry` / `REFRESH_TOKEN_EXPIRY` | `7d` | `7d` |
| `Secure` flag on auth cookies | `jwt.cookie-secure` / `COOKIE_SECURE` | `false` | Hardcoded `true` in `application-prod.yml` (independent of `COOKIE_SECURE`) |
| `SameSite` on auth cookies | `jwt.cookie-same-site` / `COOKIE_SAME_SITE` | `Lax` | `${COOKIE_SAME_SITE:Lax}` |
| Access cookie | `jwt.access-cookie-name` (not set in YAML) | Name `accessToken`, `Path=/`, `HttpOnly`, `Max-Age` = access expiry seconds | Same |
| Refresh cookie | `jwt.refresh-cookie-name`, `jwt.refresh-cookie-path` | Name `refreshToken`, `Path=/api/auth`, `HttpOnly`, `Max-Age` = refresh expiry seconds | Same |

Access and refresh tokens are **never** placed in JSON response bodies. Session endpoints return `AuthSessionResponse` (`userId`, `expiresIn` in seconds, `role`, `tokenType: "Cookie"`). Clean-up cookies on logout and password reset use the exact same `Path` values (`/` and `/api/auth`) with `Max-Age=0`.

### Application settings

| Property (env var) | Default | Meaning |
|---|---|---|
| `app.domain` (`APP_DOMAIN`) | `localhost` (`application.yml`), `nhx.finance` (`prod`) | `Domain:` field in wallet challenge message |
| `app.name` (`APP_NAME`), `app.base-url` (`APP_BASE_URL`), `app.support-email` (`APP_SUPPORT_EMAIL`), `app.admin-email` (`ADMIN_NOTIFICATION_EMAIL`) | `NHX KESY`, `http://localhost:3000`, `support@nhx.finance`, blank (`prod` requires `APP_BASE_URL`, `APP_SUPPORT_EMAIL`, `ADMIN_NOTIFICATION_EMAIL`) | Branding and links in emails; admin KYC email recipient (admin email skipped with warning if blank). Note `app.base-url` default `http://localhost:3000` is a link target, not a CORS origin. |
| `app.cors.allowed-origins` (`CORS_ALLOWED_ORIGINS`, comma-separated) | `https://www.nhx.finance,https://nhx.finance,https://admin.nhx.finance` in `application.yml` (and inherited in `prod`); `application-dev.yml` overrides with `http://localhost:3000` prepended | Bound to `CorsProperties` (falls back to the 3 HTTPS origins if list is null/empty). `https://devnhx-finance.vercel.app` is **no longer** in defaults. |
| `app.otp.expiry` | `10m` | OTP DB expiry and email expiry minutes (`app.otp.max-attempts: 5`, `app.otp.resend-cooldown: 60s`, `app.otp.max-per-hour: 5`) |
| `app.otp.hash-pepper` (`OTP_HASH_PEPPER`) | `local-dev-only-otp-pepper-change-in-production` | Pepper for OTP HMAC-SHA256 and key derivation (`nhx-outbox-aes:` prefix SHA-256) for AES-GCM outbox `sensitive_data`. `OtpProperties` validation: null or blank uses that local default; a **non-blank value shorter than 32 characters throws `IllegalArgumentException` and fails startup**. Because an empty string is blank, never leave `OTP_HASH_PEPPER` empty in prod — set a high-entropy non-blank value of **at least 32 chars** and keep it stable while encrypted OTP outbox rows are pending. In `prod`, `OtpPepperProdGuard` (`@Profile("prod")`) additionally fails startup if the pepper is blank or equals the local dev default (`OtpPepperProdGuardTest`). |
| `app.outbox.enabled`, `app.outbox.poll-interval` | `true`, `5s` | Transactional outbox relay toggle and schedule |
| `app.auth.cleanup-enabled`, `app.auth.cleanup-interval-ms` | `true`, `3600000` (not set in YAML; defaults in `RevokedAccessTokenCleaner`) | Scheduled purge of expired `revoked_access_tokens` rows (`false` in `application-test.yml`) |
| `app.wallet.challenge-ttl` | `5m` | Wallet challenge lifetime; single-use on success |
| `app.wallet.max-challenges-per-hour` | `10` | Per-user hourly challenge cap (counted from `wallet_challenges` rows created in the last hour) |
| `app.wallet.mirror-node-url` (`HEDERA_MIRROR_NODE_URL`) | `https://testnet.mirrornode.hedera.com` (`application.yml`), `https://mainnet-public.mirrornode.hedera.com` (`prod`) | Mirror Node base URL. Connect timeout 5s, read timeout 10s. |
| `app.wallet.mirror-network` (`HEDERA_MIRROR_NETWORK`) | `hedera-testnet` in `application.yml` and `application-test.yml`; `hedera-mainnet` in `application-prod.yml` (`${HEDERA_MIRROR_NETWORK:hedera-mainnet}`) | Expected Mirror Node network (`mainnet`/`hedera-mainnet` or `testnet`/`hedera-testnet`, normalized). `HederaMirrorNodeAccountVerifier.resolveMirrorNetwork` normalizes the configured value when non-blank, else infers from URL name; throws `IllegalArgumentException` at startup if neither yields a network (e.g. custom proxy URL without explicit `mirror-network` unset). Verifier requires requested wallet network == resolved mirror network. |
| `app.mint.minimum-amount-kes` | `1000000.00` | Runtime minimum enforced by `MintConventions` (also mirrored by `@DecimalMin("1000000.00")` on `MintRequest.amountKes`, so lowering only the property below 1,000,000 still hits bean validation) |
| `app.mint.kes-to-token-rate` | `1` | Rate converting KES to `tokens_amount` (8 decimal scale) |
| `app.mint.network` (`APP_MINT_NETWORK`) | `hedera-testnet` (`dev`), `hedera-mainnet` (`prod`) | Required wallet network for mint requests, approval, and execution |
| `app.mint.payment-window` | `24h` | `payment_expires_at` offset from mint creation (also refreshed on guarded reopen to `PAYMENT_PENDING` via reconcile) |
| `app.mint.payment-webhook-secret` (`PAYMENT_WEBHOOK_SECRET`) | empty | HMAC-SHA256 webhook secret; when blank the webhook endpoint returns 503 |
| `app.mint.reconciliation-enabled`, `app.mint.reconciliation-interval` | `false` (`dev`), `true` (`prod`), `30s` | Enables `MintReconciliationScheduler` (SDK status polling, timeout escalation, and payment-window expiry sweep) |
| `app.mint.unknown-outcome-timeout` | `15m` | Age threshold after which unresolved attempt checks — **including** prolonged SDK `PENDING` polling (`EXECUTION_PENDING_TIMEOUT`) — escalate a mint to `RECONCILIATION_REQUIRED` (never directly to `FAILED`) |
| `app.kyc.allow-unscanned` (`ALLOW_UNSCANNED_KYC`) | `false` | Explicit risk-acceptance override in `KycScannerConfig`: with `prod` active and no custom `MalwareScanner` bean, `false` makes startup fail with `IllegalStateException`; setting `true` permits the non-scanning `PassThroughMalwareScanner`. Fallback method is skipped when a `MalwareScanner` bean is already registered (`@ConditionalOnMissingBean`). Non-prod profiles allow pass-through fallback regardless. |
| `app.kyc.cleanup-enabled` | `true` in `application.yml` (explicitly `false` in `application-test.yml`; `matchIfMissing = true` on annotation) | Enables `KycStorageCleanupScheduler` retry worker for `kyc_storage_cleanup_tasks` (overridable via relaxed binding e.g. `APP_KYC_CLEANUP_ENABLED`). |
| `app.kyc.cleanup-interval` | `60s` (`@Scheduled` placeholder default; not set in YAML) | Fixed-delay interval for `KycStorageCleanupScheduler` (relaxed-binding env `APP_KYC_CLEANUP_INTERVAL`). |
| `app.kyc.max-file-size-bytes`, `min-image-dimension`, `max-image-dimension`, `max-image-pixels` | `10485760` (10 MiB), `50`, `12000`, `40000000` | Defaults in `KycProperties` (not listed in YAML, overridable under `app.kyc.*`) |
| `app.kyc.download-url-ttl` | `2m` (default in `KycProperties`) | Admin download URL TTL; `KycFileService` and `AzureBlobStorageService` cap it at **5 minutes** |
| `management.health.mail.enabled` | `false` (in `application.yml`) | Disables Spring Boot's mail health indicator so async outbox SMTP outages do not mark `/actuator/health` DOWN |

Multipart container limits in `application.yml`: `spring.servlet.multipart.max-file-size: 10MB`, `max-request-size: 25MB`, `file-size-threshold: 2MB`. Files exceeding per-file limits are rejected by Spring with HTTP `413` `PAYLOAD_TOO_LARGE`; validator-level per-file limit is 10 MiB (`10 * 1024 * 1024` bytes).

## Local development defaults

`application.yml` sets `spring.profiles.default: dev`, so `./mvnw spring-boot:run` activates `dev` automatically. There is **no `application-local.yml`** file in `src/main/resources`:

- The `local` name is one of the profiles accepted by `LocalFileStorageService` (`@Profile({"dev", "local", "test"})`), alongside `dev` and `test`. Running with only `--spring.profiles.active=local` does not load `application-dev.yml` datasource or MailHog settings; use the default `dev` profile for local development.
- `dev` datasource is PostgreSQL at `jdbc:postgresql://localhost:5433/nhxserver` (`DB_HOST`, `DB_PORT`, `DB_NAME` overridable), user `nhxuser`, password `nhxpass`. These match `docker-compose.yml`.
- Flyway migrates V1–V7 first; Hibernate then validates the schema (`ddl-auto: validate`). `V7` also creates `kyc_storage_cleanup_tasks` for durable orphan KYC object deletion retries.
- KYC files are stored locally under `./target/kyc-storage` (`storage.local.base-path`, overridable via `STORAGE_LOCAL_PATH`).
- SMTP targets `localhost:1025` (MailHog) with `spring.mail.properties.mail.smtp.auth: false` and STARTTLS `enable: false` / `required: false`. MailHog web UI is on `http://localhost:8025`.
- The transactional outbox relay is enabled in `dev` (`app.outbox.enabled: true`, poll interval `5s`). OTPs, password-reset codes, welcome emails, and KYC/mint notifications queued by API calls are sent asynchronously to MailHog. You can read OTP codes from the MailHog UI.
- No manual environment variables are needed for the default local flow: `JWT_SECRET` and `OTP_HASH_PEPPER` have local-dev defaults in `application.yml`, and local Azure credentials are not needed because Azure storage is `@Profile("prod")` only. In `prod`, `OtpPepperProdGuard` (`@Profile("prod")`) additionally fails startup if the pepper is blank or equals the local dev default (`OtpPepperProdGuardTest`).

## Legacy database upgrade notes

`application.yml` configures `spring.flyway.baseline-on-migrate: true` and `baseline-version: 1`:

- A **fresh empty database** runs V1 through V7 normally, ending with 15 application tables.
- An **existing non-empty database without a Flyway history table** is baselined at version `1` (V1 is marked applied, not re-executed) and Flyway applies **V2 through V7**. Baseline does not verify that existing tables match `V1__init_schema.sql`. Before baselining a real database, verify column types, nullability, constraints, and indexes against V1 and rehearse the migration on a production-like backup or staging database. If legacy tables drift from V1, subsequent `ALTER` statements or final Hibernate `validate` can fail. **Never run `flyway clean` or schema reset commands against production.**

Migration side effects to plan for:

| Migration | Effect on an upgraded legacy database |
|---|---|
| `V2__user_timestamps_and_notification_outbox.sql` | Backfills user defaults (`terms_accepted`, `kyc_status`, `role`, `created_at`), converts `users` and `newsletter_subscribers` timestamps to `TIMESTAMPTZ`, creates `notification_outbox` with status/attempt check constraints and `UNIQUE(event_type, dedupe_key)`. |
| `V3__auth_security_and_otp.sql` | **Deletes all existing rows in `refresh_tokens` and `otps` once** (plaintext refresh tokens and OTP codes cannot be reused as hashes). Refresh sessions are all terminated (users must obtain new refresh tokens by verifying OTP or logging in). Previously issued pre-upgrade JWT access tokens lack a numeric `ver` claim and are rejected by `JwtAuthenticationFilter` (`ver` is mandatory and must equal `users.token_version`, which defaults to `0` for upgraded rows), so pre-upgrade access tokens cannot continue after deploy; `revoked_access_tokens` starts empty. Adds `token_version` to `users`, refresh `family_id` rotation columns, OTP `purpose`/attempt columns, partial unique index `uk_otps_active_purpose (email, purpose) WHERE used = false`, and `revoked_access_tokens`. |
| `V4__wallet_verification.sql` | Dynamically drops **every** single-column unique constraint on `wallets(wallet_address)` via `pg_constraint` lookup (including Hibernate auto-named constraints, not just `uk_wallets_wallet_address`), adds `network`, `public_key`, `key_type`, `status`, `verified_at` (null on legacy rows since V1 had no such column), `version`, `created_at`, and backfills **all existing wallets** with `network = COALESCE(network, 'hedera-mainnet')`, `status = 'PENDING_VERIFICATION'`, `version = 0` so legacy addresses cannot receive mints until ownership is re-verified. Adds `UNIQUE(wallet_address, network)`, `chk_wallets_status`, `chk_wallets_active_verified`, and `wallet_challenges`. **Mainnet backfill assumption:** historical registrations were assumed mainnet. Testnet deployments must review and update legacy wallet `network` values accordingly (or require users to re-verify on the intended network) before minting resumes. |
| `V5__mint_payment_workflow.sql` | Maps legacy mint status `'PENDING'` and legacy `'CONFIRMED'` both to `PAYMENT_PENDING` (a legacy confirmed flag is treated as unverified for payment purposes — finance or the webhook must confirm a real receipt before approval), `'MINTED'` to `MINT_CONFIRMED`, and `'TRANSFERRED'` to `COMPLETED`. Any other unmapped legacy status is set to `FAILED` with `failure_reason = 'LEGACY_UNMAPPED_STATUS'`. Backfills `tokens_amount` from `amount_kes` assuming 1:1 peg, fills `tokens_minted` for historical `MINT_CONFIRMED`/`COMPLETED` rows, deduplicates legacy `payment_reference` and `provider_receipt` by nulling duplicate values beyond the first, adds status/amount check constraints, partial unique indexes, `mint_audit_events` (with immutability trigger and FK to `mints`), and `mint_execution_attempts`. |
| `V6__kyc_aggregate.sql` | Creates `kyc_cases` (one per user), backfills cases for users whose `kyc_status` is non-`UNVERIFIED` or who have documents, links every `kyc_documents` row via `kyc_case_id` with sequential `submission_number`, and sets document status with exact rule `CASE WHEN d.is_current THEN c.status ELSE 'SUPERSEDED' END` — so the current document's backfilled `status` equals the case status (a legacy `UNVERIFIED` case's current document is `UNVERIFIED`, **not** forced to `'SUBMITTED'`) and non-current rows are `SUPERSEDED` (`is_current = false`). Adds `UNIQUE(kyc_case_id, submission_number)` and partial unique `uk_kyc_documents_one_current` (`is_current = TRUE`), converts `kyc_documents.submitted_at` to `TIMESTAMPTZ NOT NULL`, and creates `kyc_audit_events` with an UPDATE/DELETE-blocking trigger and **no database foreign keys**. |
| `V7__kyc_storage_cleanup_tasks.sql` | Creates `kyc_storage_cleanup_tasks` (`id UUID` PK, `object_key VARCHAR(512) NOT NULL` with `uk_kyc_storage_cleanup_object_key` UNIQUE, `reason VARCHAR(64) NOT NULL`, `attempts INTEGER NOT NULL DEFAULT 0`, `next_attempt_at TIMESTAMPTZ NOT NULL`, `last_error VARCHAR(255)`, `created_at TIMESTAMPTZ NOT NULL`, index `idx_kyc_storage_cleanup_due (next_attempt_at)`). Backs the durable KYC orphan-object deletion retry worker (`KycStorageCleanupService` / `KycStorageCleanupScheduler`). |

**Migration proof in tests:** `src/test/java/com/javaguy/nhx/repository/LegacyMigrationIntegrationTest.java` (`LegacyMigrationIntegrationTest.flywayBaselinesPopulatedLegacyV1SchemaAndAppliesV2ThroughV7WithInvariants`) runs real Flyway against a Testcontainers `postgres:16-alpine` database seeded with raw `V1` DDL and populated legacy data: an auto-style renamed wallet unique constraint `uk_wallet_hibernate_4f9a2c`, plaintext `refresh_tokens` and `otps` rows, legacy mint statuses (`PENDING`, `CONFIRMED`, `MINTED`, `TRANSFERRED`), and multi-submission KYC documents. It executes `migrate()` with `baselineOnMigrate(true)` / `baselineVersion("1")` plus `validate()` and asserts V7 recorded successfully, token/OTP tables emptied, legacy mint statuses mapped to `PAYMENT_PENDING` (2) / `MINT_CONFIRMED` (1) / `COMPLETED` (1), all legacy wallets `PENDING_VERIFICATION` with null `verified_at`, zero leftover single-column wallet unique constraints, `token_version = 0`, all documents linked to backfilled cases, exactly one current document per case, and every current document's `status` equal to its case `status`.

## Deployment, CI, and security scanning

### Docker image

`Dockerfile` is a two-stage build:

1. Build stage `maven:3.9.11-eclipse-temurin-21` in `/workspace` copies `pom.xml`, `mvnw`, `.mvn`, `src`, and runs `mvn -B -DskipTests package` — **packaging-only** step inside the Docker image build (`-DskipTests` skips test execution in that image layer only; tests are never skipped in CI `verify` or in `deploy.yml` `build`, which must pass `./mvnw -B clean verify` before deployment is allowed). `.dockerignore` excludes `target/`, `.git/`, `.github/`, `.idea/`, `*.iml`, `architecture/`, and `docs/` from the build context.
2. Runtime stage `eclipse-temurin:21-jre-alpine` creates non-root group/user `app`, copies `/workspace/target/nhx-*.jar` to `/app/app.jar` owned by `app:app`, switches to `USER app`, sets `ENV SPRING_PROFILES_ACTIVE=prod`, exposes `8080`, defines `HEALTHCHECK` hitting `http://127.0.0.1:8080/actuator/health` every 30s (`start-period=45s`, `retries=3`), and starts with `java -XX:MaxRAMPercentage=75 -jar /app/app.jar`.

Build and run:

```bash
docker build -t nhxkesy .
docker run --rm -p 8080:8080 --env-file prod.env nhxkesy
```

Because the container defaults to `SPRING_PROFILES_ACTIVE=prod`:

- It fails fast if required `prod` environment variables are missing (or `JWT_SECRET` < 32 UTF-8 bytes, or `OTP_HASH_PEPPER` non-blank < 32 chars). In `prod`, `OtpPepperProdGuard` (`@Profile("prod")`) additionally fails startup if the pepper is blank or equals the local dev default (`OtpPepperProdGuardTest`).
- **It also fails fast at startup if no real `MalwareScanner` bean is registered** (`KycScannerConfig`), unless a real scanner bean is supplied in custom packaging or an operator explicitly sets `ALLOW_UNSCANNED_KYC=true` (`app.kyc.allow-unscanned=true`) as a documented risk-acceptance override. Passing only the 16 required env vars in a plain `docker run` will not bypass that production guard.
- It uses `AzureBlobStorageService` (private Azure container configured by `STORAGE_*` vars), sets `jwt.cookie-secure: true`, and keeps `/actuator/health` public (mail health indicator disabled via `management.health.mail.enabled: false`).

### Production environment variables

Exact unresolved-no-default placeholders from `application-prod.yml` (**16 variables** with no `:` default), plus startup guard rules:

| Variable | Required for `prod` startup? | Property / usage and notes |
|---|---|---|
| `DB_HOST` | Yes (`${DB_HOST}`, no default) | `spring.datasource.url` host |
| `DB_PORT` | Yes (`${DB_PORT}`, no default) | `spring.datasource.url` port |
| `DB_NAME` | Yes (`${DB_NAME}`, no default) | `spring.datasource.url` database name |
| `DB_PASSWORD` | Yes (`${DB_PASSWORD}`, no default) | `spring.datasource.password` (`DB_USERNAME` defaults to `postgres` via `${DB_USERNAME:postgres}`) |
| `MAIL_USERNAME` | Yes (`${MAIL_USERNAME}`, no default) | `spring.mail.username` (also default `From` header if non-blank, else `no-reply@nhx.finance`) |
| `MAIL_PASSWORD` | Yes (`${MAIL_PASSWORD}`, no default) | `spring.mail.password` (SMTP auth and required STARTTLS enabled in `prod`) |
| `STORAGE_ACCOUNT_NAME` | Yes (`${STORAGE_ACCOUNT_NAME}`, no default) | `spring.cloud.azure.storage.blob.account-name` -> `AzureBlobConfig` container client |
| `STORAGE_ACCOUNT_KEY` | Yes (`${STORAGE_ACCOUNT_KEY}`, no default) | `spring.cloud.azure.storage.blob.account-key` |
| `STORAGE_CONTAINER_NAME` | Yes (`${STORAGE_CONTAINER_NAME}`, no default) | `spring.cloud.azure.storage.blob.container-name` (container must exist and stay private) |
| `JWT_SECRET` | Yes (`${JWT_SECRET}`, no default) | HS256 secret; **must be >= 32 UTF-8 bytes** or `JwtTokenProvider.init()` fails startup |
| `OTP_HASH_PEPPER` | Yes (`${OTP_HASH_PEPPER}`, no default) | `app.otp.hash-pepper`: `OtpProperties` throws `IllegalArgumentException` on a non-blank value < 32 chars. Never set it to an empty string either — blank values fall back to the known local dev pepper. Set a non-blank high-entropy **>=32-char** secret and keep it stable while outbox OTP ciphertext is pending. In `prod`, `OtpPepperProdGuard` (`@Profile("prod")`) additionally fails startup if the pepper is blank or equals the local dev default (`OtpPepperProdGuardTest`). |
| `APP_BASE_URL` | Yes (`${APP_BASE_URL}`, no default) | `app.base-url` for links in email templates |
| `APP_SUPPORT_EMAIL` | Yes (`${APP_SUPPORT_EMAIL}`, no default) | `app.support-email` |
| `ADMIN_NOTIFICATION_EMAIL` | Yes (`${ADMIN_NOTIFICATION_EMAIL}`, no default) | `app.admin-email` and `admin.notification.email` recipient for `KYC_SUBMITTED_ADMIN` outbox emails |
| `SDK_URL` | Yes (`${SDK_URL}`, no default) | `sdk.url` external token SDK base URL (used at mint/transfer execution time) |
| `SDK_API_KEY` | Yes (`${SDK_API_KEY}`, no default) | `sdk.sdk-api-key` bearer credential sent to external token SDK |

In addition to those 16 env vars, `prod` startup needs a registered `MalwareScanner` bean (unless `ALLOW_UNSCANNED_KYC=true` is deliberately set).

Production variables with defaults (recommended to review explicitly):

| Variable | Prod default | Recommendation |
|---|---|---|
| `ALLOW_UNSCANNED_KYC` | `false` (`app.kyc.allow-unscanned` -> `${ALLOW_UNSCANNED_KYC:false}`) | Keep `false` and provide a real `MalwareScanner` bean (ClamAV/Defender integration). Set `true` only as an explicit, reviewed temporary risk-acceptance opt-in — it means KYC files are **not** malware-scanned. |
| `PAYMENT_WEBHOOK_SECRET` | Empty (`${PAYMENT_WEBHOOK_SECRET:}`) — webhook disabled (503) | Set a strong random secret to enable `POST /api/webhooks/payments/mint`; keep blank intentionally only if all payment confirmation is manual `ADMIN` confirmation. |
| `APP_MINT_NETWORK` | `hedera-mainnet` (`${APP_MINT_NETWORK:hedera-mainnet}`) | Must match `HEDERA_MIRROR_NETWORK` and the networks on which users verify wallets. |
| `HEDERA_MIRROR_NETWORK` | `hedera-mainnet` in `prod` (`${HEDERA_MIRROR_NETWORK:hedera-mainnet}`) | Explicit mirror network enforced by `HederaMirrorNodeAccountVerifier` (`WalletMismatchException` on network mismatch). Set explicitly (`hedera-testnet` or `hedera-mainnet`) when using custom proxy Mirror Node URLs. |
| `HEDERA_MIRROR_NODE_URL` | `https://mainnet-public.mirrornode.hedera.com` | Mirror base URL; network match is now governed by `HEDERA_MIRROR_NETWORK` (not just URL substring, though blank `mirror-network` falls back to URL name inference). |
| `CORS_ALLOWED_ORIGINS` | `https://www.nhx.finance,https://nhx.finance,https://admin.nhx.finance` (`application.yml` `app.cors.allowed-origins`) | Comma-separated exact origins (`CorsProperties`). Defaults do not include `localhost` or preview origins in prod. `X-Trace-Id` is exposed via CORS automatically. |
| `MULTISIG_API_URL` | `http://localhost:8082` (from `application.yml` `multisig.api.url: ${MULTISIG_API_URL:http://localhost:8082}`) | **`application-prod.yml` no longer overrides `multisig.api.url`**, so this variable is optional with a localhost default. `UnsignedTransactionService` is not invoked by controllers or active mint flow. `ACCOUNT_ID` defaults blank; `MULTISIG_NETWORK` defaults `mainnet`. |
| `app.kyc.cleanup-enabled` / `app.kyc.cleanup-interval` (relaxed-binding env `APP_KYC_CLEANUP_ENABLED` / `APP_KYC_CLEANUP_INTERVAL` or config properties) | `true` (in `application.yml`) / `60s` (`@Scheduled` placeholder default) | Controls `KycStorageCleanupScheduler` retry of `kyc_storage_cleanup_tasks`. Keep enabled in prod and monitor `kyc_storage_cleanup_tasks` backlog operationally (no dedicated Micrometer gauge exists for this table today). |
| `ACCESS_TOKEN_EXPIRY` / `REFRESH_TOKEN_EXPIRY` | `15m` / `7d` | Prefer duration strings (`15m`, `7d`) over bare numbers (numbers bind as milliseconds under `@DurationUnit(MILLIS)`). |
| `COOKIE_SAME_SITE` | `Lax` | Keep `Lax` unless cross-site cookie requirements are reviewed; `jwt.cookie-secure` is literal `true` in `prod`. |
| `MAIL_HOST` / `MAIL_PORT` | `smtp.gmail.com` / `587` | Override for non-Gmail SMTP provider; auth + STARTTLS stay required in `prod`. SMTP outages do not fail `/actuator/health` (`management.health.mail.enabled: false`), so monitor outbox `DEAD` gauge too. |
| `sdk.idempotency-guaranteed` (property; env relaxed binding `SDK_IDEMPOTENCYGUARANTEED` or `SDK_IDEMPOTENCY_GUARANTEED`, not mapped in prod YAML) | `false` (from `application.yml`) | Keep `false` until external SDK idempotency and status lookup semantics are verified. Also verify all SDK response field names (`status`, explicit txId fields, `amount`) with the deployed SDK before production cutover. |

### Continuous integration

`.github/workflows/ci.yml` (`name: CI`) triggers on pushes to `main`, pull requests targeting `main`, and `workflow_dispatch`. It uses `permissions: contents: read` and concurrency group `ci-${{ github.workflow }}-${{ github.ref }}` with `cancel-in-progress: true`. Two jobs:

1. **`verify`** (`ubuntu-latest`, `timeout-minutes: 30`):
   - Checks out code and sets up JDK 21 via `actions/setup-java@v4` (`distribution: temurin`, Maven cache enabled).
   - Runs `./mvnw -B clean verify` (unit, controller slice, and PostgreSQL Testcontainers integration tests plus JaCoCo report).
   - Uploads `verified-app-jar` from `target/nhx-*.jar` (`actions/upload-artifact@v4`, `if-no-files-found: error`).
   - Always uploads `test-reports-${{ github.run_attempt }}` containing `target/surefire-reports/` and `target/site/jacoco/` (`if-no-files-found: ignore`).
2. **`dev-startup-smoke`** (`needs: verify`, `ubuntu-latest`, `timeout-minutes: 10`):
   - Downloads `verified-app-jar` into `target` (does not rebuild).
   - Runs `docker compose up -d --wait postgres mailhog` on the GitHub runner.
   - Starts the verified jar with `SPRING_PROFILES_ACTIVE=dev SERVER_PORT=18080 DB_HOST=127.0.0.1 DB_PORT=5433` via `nohup java -jar`, polling up to 60 × 2s for `http://127.0.0.1:18080/actuator/health` to return JSON containing `"status":"UP"`.
   - Asserts `GET /api/user` without auth returns HTTP `401` with both `"code"` and `"traceId"` in the body, and asserts `GET /v3/api-docs` succeeds (`curl -fsS`).
   - Always cleans up by stopping the app PID, printing the last 120 log lines, and running `docker compose down -v`.

### Manual Azure deployment

`.github/workflows/deploy.yml` (`name: Deploy to Azure Web App`) runs **only on manual `workflow_dispatch`** with required choice input `app_name` (`nhxkesy` or `nhx`).

- Concurrency group `azure-deploy-${{ github.event.inputs.app_name }}` with `cancel-in-progress: false` (deployments to the same target do not cancel each other).
- Job `build`: JDK 21 Temurin, runs `./mvnw -B clean verify` — **tests are never skipped and gate deployment** — then uploads artifact `java-app-${{ github.run_id }}` (`target/nhx-*.jar`).
- Job `deploy`: `needs: build`, downloads the exact verified JAR artifact and deploys with `azure/webapps-deploy@v3` to slot `Production`:
  - If `app_name == 'nhxkesy'`: Azure Web App `nhxkesy`, publish profile secret `AZUREAPPSERVICE_PUBLISHPROFILE_EBD4A1E110F244EF9ABDA1988A6A4E7D`.
  - If `app_name == 'nhx'`: Azure Web App `nhx`, publish profile secret `AZUREAPPSERVICE_PUBLISHPROFILE_10E9705780874278A413D4E1B7093A68`.

The former automatic per-app push workflows (`main_nhx.yml` and `main_nhxkesy.yml`) were removed and consolidated into this single explicit manual workflow. Pushing one commit no longer blindly auto-publishes the same artifact to two different Azure Web Apps, and both targets share a single test-gated build with explicit per-target publish-profile secrets. `deploy.yml` deploys a JAR to existing Azure Web Apps; it does not provision Azure Web App configuration settings or database instances — the required `prod` environment variables above must be configured on the target App Service.

### Security scanning

`.github/workflows/security.yml` (`name: Security`) triggers on push to `main`, PR to `main`, weekly schedule `cron: '23 4 * * 1'` (Monday 04:23 UTC), and manual `workflow_dispatch`:

| Job | Runs when | What it does |
|---|---|---|
| `dependency-review` | Pull requests only | `actions/dependency-review-action@v4` with `fail-on-severity: high`. |
| `secret-scan` | Every workflow run (push, PR, schedule, manual) | `actions/checkout@v4` with `fetch-depth: 0`, then TruffleHog pinned to full commit SHA `trufflesecurity/trufflehog@3dc82c45120c916f3c5bbc5d56f4a75bbb70cb47` scanning `base` (`pull_request.base.sha` on PR, otherwise `github.event.before`) to `head` (`github.sha`) with `extra_args: --only-verified`. |
| `sbom` | Every workflow run | JDK 21 Temurin, `./mvnw -B org.cyclonedx:cyclonedx-maven-plugin:2.9.3:makeBom -DoutputFormat=json` producing `target/bom.json`, uploaded as artifact `sbom` (`if-no-files-found: error`). |
| `container-scan` | Every workflow run | Builds Docker image `nhxkesy:${{ github.sha }}` (`docker build`), scans with `aquasecurity/trivy-action@v0.36.0` with `severity: CRITICAL,HIGH`, `ignore-unfixed: true` (fixable HIGH/CRITICAL findings fail), `exit-code: '1'`, `format: table`. |
| `weekly-dependency-check` | Schedule or `workflow_dispatch` only | `./mvnw -B org.owasp:dependency-check-maven:13.1.0:check -DfailBuildOnCVSS=7` (CVSS >= 7 fails build) and always uploads HTML report `target/dependency-check-report.html` as artifact `dependency-check-report` (`if-no-files-found: ignore`). |

Note on NVD data for OWASP dependency check: running `13.1.0` locally or in CI needs network access to NVD (and an NVD API key is recommended for rate limits, though the workflow as committed passes no NVD API key argument).
