![NHX KESY payment-gated Hedera issuance overview with workflow states and shield badge](docs/images/banner.png)

<div align="center">

**Payment-gated KESY token issuance backend on Hedera HTS, built with Java 21 and Spring Boot 4.1.3.**

### [Run it locally](#quickstart)

[How it works](#how-it-works) · [API reference](docs/api-reference.md) · [Configuration](docs/configuration-and-deployment.md) · [Threat model](docs/threat-model.md)

</div>

## What it does

NHX KESY is the Spring Boot backend for issuing a KES-denominated token (KESY) on Hedera. It handles user signup and browser sessions, case-based KYC review, wallet ownership verification, fiat payment confirmation, four-eyes mint approval, idempotent token minting and transfer, and email notifications.

This is a reference/portfolio backend implementation, not a hosted client service. It is **not currently deployed or running on Azure**; running locally with PostgreSQL and MailHog works out of the box with Docker and JDK 21.

What it focuses on:

- **One confirmed payment, at most one mint and transfer:** amount and destination always come from database records, never from admin request bodies.
- **Idempotent chain calls:** one persisted execution attempt per mint leg with a stable idempotency key, timeouts that never auto-fail a mint, and status-lookup reconciliation.
- **Proof of wallet control:** single-use signed challenges verified against the account's on-chain Hedera public key via Mirror Node, not client-supplied addresses alone.
- **Explicit security boundaries:** HttpOnly cookie sessions with CSRF, rotating hashed refresh tokens with family replay revocation, purpose-bound hashed OTPs, and KYC review state kept separate from historical submissions.
- **Reproducible persistence:** Flyway migrations `V1`–`V7` own the 15-table PostgreSQL schema; Hibernate runs `ddl-auto: validate` everywhere and never creates tables.

## How it works

![Payment-gated mint flow connecting wallet proof, payment confirmation, four-eyes approval, token SDK execution, and PostgreSQL](docs/images/flow.png)

Happy-path status chain (`MintStateMachine`):

```text
REQUESTED -> PAYMENT_PENDING -> PAYMENT_CONFIRMED -> APPROVED
  -> MINT_SUBMITTED -> MINT_CONFIRMED -> TRANSFER_SUBMITTED -> COMPLETED
```

Non-terminal `RECONCILIATION_REQUIRED` holds money movement for an audited `ADMIN` decision with evidence guards. `REJECTED` and `FAILED` are terminal. Payment timeouts or unknown SDK outcomes never move a mint directly to `FAILED`.

Key design choices (each has an ADR):

1. **Payment and state machine gates** ([ADR 0001](docs/adr/0001-payment-gated-mint-state-machine.md)): approval requires `PAYMENT_CONFIRMED` with a non-blank `providerReceipt`; execution requires four-eyes separation (`approverId != executorId`) and re-checks wallet verification and network. Manual reconciliation is restricted to five evidence-guarded targets and cannot synthesize `APPROVED` or `*_SUBMITTED`.
2. **Idempotent execution under ambiguity** ([ADR 0002](docs/adr/0002-idempotent-execution-and-reconciliation.md)): attempt row and `kesy-mint-{mintId}` / `kesy-transfer-{mintId}` keys commit before HTTP. Calls run outside database transactions with connect and read timeouts and no Resilience4j retry on POST. Re-POST after `NOT_FOUND` only happens when `sdk.idempotency-guaranteed=true`, reusing the exact persisted key.
3. **Wallet ownership before payout** (`WalletVerificationService`): challenges bind domain, network, canonical `shard.realm.num` address, user ID, nonce, and expiry. Signatures are checked with the Hedera Java SDK (`2.64.0`, ED25519 and ECDSA) and matched to the account's public key from Mirror Node.
4. **Session and OTP integrity** ([ADR 0003](docs/adr/0003-browser-session-and-otp-security.md)): tokens are only set in cookies (`accessToken` at `/`, `refreshToken` at `/api/auth`), never in JSON bodies. Refresh tokens are opaque SHA-256-hashed values rotated atomically by `familyId`; replay revokes the whole family in a committed transaction. Access tokens carry `ver` and `jti` and are checked against `users.token_version`, enabled state, and `revoked_access_tokens` on each request. OTPs are HMAC-SHA256 hashed per `OtpPurpose` (`EMAIL_VERIFICATION` vs `PASSWORD_RESET`) with 5 attempts and committed counters.
5. **KYC aggregate and outbox boundaries** ([ADR 0004](docs/adr/0004-kyc-aggregate-storage-and-outbox.md)): `KycCase` drives review state and `User.kycStatus`; old submissions are `SUPERSEDED` snapshots. Uploads run outside DB transactions with magic-byte, dimension, and SHA-256 checks plus compensation and durable orphan cleanup retries. Notifications are written to `notification_outbox` in the same business transaction and sent asynchronously by a `FOR UPDATE SKIP LOCKED` relay.

## Quickstart

### Requirements

- **JDK 21** (`pom.xml` sets `<java.version>21</java.version>`; run Maven with Java 21 rather than newer local JDKs so JaCoCo and compiler behavior match CI).
- **Docker with Compose v2** (for PostgreSQL and MailHog locally, and for Testcontainers during tests). H2 is not used.

Default `dev` profile settings come from `application-dev.yml`:

| Piece | Local default |
|---|---|
| HTTP port | `8080` (override with `SERVER_PORT`) |
| PostgreSQL | `localhost:5433`, database `nhxserver`, user `nhxuser`, password `nhxpass` (override `DB_HOST`/`DB_PORT`/`DB_NAME`/`DB_USERNAME`/`DB_PASSWORD` or compose `POSTGRES_HOST_PORT`) |
| MailHog SMTP / UI | `localhost:1025` / web UI at `http://localhost:8025` (MailHog captures outgoing emails; nothing is sent to real recipients) |
| Storage / network | KYC files in `./target/kyc-storage`; token network `hedera-testnet`; reconciliation scheduler off by default in `dev`; notification outbox relay on |

### 1. Start PostgreSQL and MailHog

```bash
docker compose up -d postgres mailhog
```

Success looks like both containers reporting `Healthy` when you run `docker compose ps`.

If host port `5433` is already taken on your machine, remap only Postgres:

```bash
POSTGRES_HOST_PORT=55433 docker compose up -d postgres mailhog
```

### 2. Start the application

On a clean machine with default ports:

```bash
./mvnw spring-boot:run
```

The default profile is `dev` (`spring.profiles.default: dev` in `application.yml`). Flyway runs `V1`–`V7` and Hibernate validates the schema. You do not need Azure credentials or a JWT secret file for local `dev`; safe local defaults are in `application.yml`.

On the busy-port alternative above (`POSTGRES_HOST_PORT=55433` or another HTTP port if `8080` is in use):

```bash
DB_PORT=55433 ./mvnw spring-boot:run
# or with an alternate HTTP port too:
DB_PORT=55433 SERVER_PORT=18080 ./mvnw spring-boot:run
```

### 3. Confirm it is healthy

With default port `8080`:

```bash
curl -fsS http://localhost:8080/actuator/health
curl -fsS http://localhost:8080/v3/api-docs >/dev/null
```

Actual response from the health endpoint verified on this checkout:

```json
{"groups":["liveness","readiness"],"status":"UP"}
```

Swagger UI is at `http://localhost:8080/swagger-ui.html` and OpenAPI JSON at `http://localhost:8080/v3/api-docs` (both public; replace `8080` if you set `SERVER_PORT`). Stop local containers with `docker compose down` (`down -v` also removes the local database volume).

## Try it

Request a signup verification OTP (public endpoint, CSRF-exempt). This exact request returned on a local `dev` run:

```bash
curl -i -X POST http://localhost:8080/api/auth/signup \
  -H 'Content-Type: application/json' \
  -d '{"email":"reader@example.com","password":"ReadmePass123!"}'
```

Response headers and body (trimmed to relevant fields):

```text
HTTP/1.1 201
Content-Type: application/json
X-Trace-Id: 33fc67d5a1484a69a03ca5ffa84848e0

{"message":"OTP sent to email"}
```

What happens next:

1. The user row (`enabled=false`, `emailVerified=false`) and HMAC-hashed OTP row commit together with an encrypted OTP payload in `notification_outbox`.
2. The outbox relay sends the verification email to MailHog within a few seconds. Open `http://localhost:8025`, read the 6-digit code, and submit it to `POST /api/auth/verify-otp` with `{ "email": "reader@example.com", "otp": "<code-from-mailhog>" }`. `POST /api/auth/verify-otp` returns `200`, sets the session cookies, and returns only `{userId, expiresIn, role, tokenType}` in JSON.
3. Browser-like clients call `GET /api/auth/csrf` to get the `XSRF-TOKEN` cookie and send it back as header `X-XSRF-TOKEN` on `POST`/`PATCH`/`PUT`/`DELETE` calls to protected routes such as `/api/user/details`. Sending cookies without that header returns `403` with code `CSRF_TOKEN_INVALID`.

API groups at a glance (full request/response fields, statuses, and error codes in [`docs/api-reference.md`](docs/api-reference.md)):

| Group | Base path | Highlights |
|---|---|---|
| Auth | `/api/auth` | `POST /signup`, `/verify-otp`, `/login`, `/refresh`, `/logout`, `/forgot-password`, `/reset-password`, `/resend-otp`; `GET /csrf` |
| User | `/api/user` | `POST /details`, `POST /` (profile), `GET /`, `GET /mints` (KYC profile + mint history) |
| Wallets | `/api/wallet` | `POST /challenge`, `POST /verify`, `GET /list` (`POST /add` was removed) |
| User KYC | `/api/kyc` | `POST /initiate`, `POST /submit` (multipart), `GET /status`, `GET /files/{documentId}/content` |
| Admin KYC | `/api/admin/kyc` | List masked cases, `PATCH /{kycId}/status` decisions, private file streams and download URLs (`ADMIN`/`KYC_REVIEWER`) |
| User mints | `/api/kesy` | `POST /mint` (201 new, 200 idempotent replay; optional `Idempotency-Key` header), `GET /mint/{requestId}` |
| Payment webhook | `/api/webhooks/payments` | `POST /mint` with HMAC-SHA256 `X-Payment-Signature` (`PAYMENT_WEBHOOK_SECRET`; returns `503` while unconfigured) |
| Admin mints & users | `/api/admin` | Mint list, `/mints/{id}/approve`, `/reject`, `/execute`, `/reconcile`, `/payments/confirm`, audit/attempt views; `PATCH /users/{userId}/enabled` |
| Public health / docs | `/actuator` and `/v3/api-docs` | `/actuator/health`, `/actuator/health/**`, `/actuator/info` public; metrics/Prometheus require `ADMIN` |

Error responses are RFC 7807 `application/problem+json` with `code`, `traceId`, `timestamp`, and an `X-Trace-Id` header; details are in the [error contract](docs/api-reference.md#error-contract-and-trace-ids) and [removed legacy endpoints](docs/api-reference.md#removed-legacy-endpoints) sections.

## Tests

Every full-context and database test runs against PostgreSQL `16-alpine` in Testcontainers via `BaseIntegrationTest` and `@ServiceConnection` — no H2 compatibility mode.

```bash
./mvnw clean verify
```

Last verified on this exact `main` tree with JDK 21 (`./mvnw clean verify`):

```text
[INFO] Tests run: 474, Failures: 0, Errors: 0, Skipped: 0
[INFO] BUILD SUCCESS
```

JaCoCo line coverage from the same run: **84.19%** (`3228/3834` lines). `SecurityConfig` and `AdminMintService` are covered by unit, slice, and integration tests. Test cases and class map are in [`docs/testing.md`](docs/testing.md).

![Real Maven clean verify summary showing 474 passing tests and live health endpoint JSON output](docs/images/verified.png)

Dangerous cases exercised on real PostgreSQL:

- 20 concurrent mint submissions with one idempotency key create one mint row; concurrent execution of one approved mint sends one mint POST.
- SDK read timeout after request acceptance stays `MINT_SUBMITTED` (not `FAILED`) and reconciles through status lookup without a duplicate mint POST.
- Two concurrent payment confirmations with the same provider receipt credit at most one mint; identical replays do not double-audit.
- Concurrent OTP consumption succeeds at most once and wrong-attempt increments commit before the 401 is thrown.
- 20 concurrent refreshes of one token produce exactly one successful rotation; replay of a rotated token revokes its whole family.
- Two concurrent reviews of one KYC version have one winner, and decisions on superseded submissions cannot overwrite current user status.
- Expired or replayed wallet challenges fail, and two concurrent verifies of one challenge produce one `ACTIVE` wallet.
- `LegacyMigrationIntegrationTest` baselines a populated pre-Flyway V1 database and migrates it through `V2`–`V7` with invariants intact.

## Configuration

Common settings (complete property tables, profile differences, JWT details, Flyway migration tables, and production environment variables in [`docs/configuration-and-deployment.md`](docs/configuration-and-deployment.md)):

| Setting | Local default | Production note |
|---|---|---|
| `jwt.access-token-expiry` (`ACCESS_TOKEN_EXPIRY`) | `15m` | `15m` (Duration strings or legacy ms numbers bind) |
| `jwt.refresh-token-expiry` (`REFRESH_TOKEN_EXPIRY`) | `7d` | `7d` (DB expiry, JWT exp, and cookie maxAge all use the same `Duration`) |
| `jwt.cookie-secure` (`COOKIE_SECURE`) | `false` | `true` (hardcoded in `application-prod.yml`) |
| `app.mint.minimum-amount-kes` | `1000000.00` | `1000000.00` KES minimum; DTO `@DecimalMin` and `AppConstants` aligned |
| `app.mint.network` | `hedera-testnet` | `hedera-mainnet` default (`APP_MINT_NETWORK`) |
| `app.mint.payment-webhook-secret` (`PAYMENT_WEBHOOK_SECRET`) | Blank (webhook returns `503`) | Set a strong random secret to enable HMAC payment callbacks |

Before any real production start:

- **Flyway baselining and legacy data effects:** existing non-empty databases without Flyway history baseline at version `1` and apply `V2`–`V7`. `V3` clears `refresh_tokens` and `otps` once, and `ver` is mandatory on access JWTs, so **all sessions require re-login** on deploy. Legacy wallets become `PENDING_VERIFICATION` and cannot receive mints until ownership is re-proven. Rehearse on a backup and review the [legacy upgrade table](docs/configuration-and-deployment.md#legacy-database-upgrade-notes).
- **Required production environment:** `application-prod.yml` has 16 environment placeholders with no defaults (`DB_*`, `MAIL_USERNAME`/`MAIL_PASSWORD`, `STORAGE_*`, `JWT_SECRET`, `APP_BASE_URL`, `APP_SUPPORT_EMAIL`, `ADMIN_NOTIFICATION_EMAIL`, `OTP_HASH_PEPPER`, `SDK_URL`, `SDK_API_KEY`). `JWT_SECRET` and `OTP_HASH_PEPPER` must be at least 32 characters and non-default (`OtpPepperProdGuard`).
- **CI and deployment:** [CI](https://github.com/nhx-finance/nhx-kesy/actions/workflows/ci.yml) and [Security](https://github.com/nhx-finance/nhx-kesy/actions/workflows/security.yml) workflows pass on `main` (tests, dev startup smoke, SBOM, secret scan, Trivy image scan, dependency review). Deployment is **manual only** via `deploy.yml` (`workflow_dispatch` choosing `nhxkesy` or `nhx` after `./mvnw -B clean verify`); merging to `main` never deploys to Azure. See [deployment details](docs/configuration-and-deployment.md#deployment-ci-and-security-scanning).

## Known limits

- **Not currently hosted or running:** Azure deployment workflows and `Dockerfile` exist, but the hosted service is not running and live Azure Web App deployment was not performed.
- **External token SDK contract must be confirmed:** `AdminMintService` calls an external HTTP service (`sdk.url`) for `/api/mint`, `/api/token/transfer`, and status lookup (`sdk.status-path`, default `/api/operations/{key}`). That service is not in this repo. Confirm its status vocabulary and JSON fields before enabling `sdk.idempotency-guaranteed=true` (default is `false`, fail-closed).
- **Payment rail boundary:** payment confirmation comes from HMAC-authenticated webhooks or manual admin confirmation with receipt numbers. An M-Pesa Daraja STK push/transaction-status client is not implemented in this repo.
- **Malware scanner is a port plus guard, not a bundled antivirus engine:** magic bytes, MIME/extension match, image dimensions, and hash checks run on every upload, but the default scanner only performs a pass-through check outside `prod`. `prod` refuses to start without a `MalwareScanner` bean unless `ALLOW_UNSCANNED_KYC=true` is explicitly set.
- **PII and multi-instance limits:** KYC `document_number` and personal details are stored in plaintext in PostgreSQL (masked in admin list DTOs; disk/TDE encryption and least-privilege DB roles required). Login and wallet-signature attempt limiters are per-JVM Caffeine caches (put a shared gateway/Redis limiter in front for multi-instance deployments).
- **External services tested with fakes/mocks:** local verification covered PostgreSQL, Flyway, mail delivery to MailHog, HTTP fakes for the token SDK, and unit tests for Mirror Node and Azure Blob calls; no live Hedera testnet mint or live Azure Blob upload was executed here.

## Documentation

| Topic | Where to read it |
|---|---|
| Full endpoint tables, cookie/CSRF contract, confirmation rules, error codes, removed routes | [docs/api-reference.md](docs/api-reference.md) |
| Profiles, settings, Flyway V1–V7 migration/baseline tables, Docker, CI, manual deployment, prod env vars | [docs/configuration-and-deployment.md](docs/configuration-and-deployment.md) |
| Security controls and PII handling | [docs/security-and-pii.md](docs/security-and-pii.md) · [docs/threat-model.md](docs/threat-model.md) |
| Mermaid component and sequence diagrams, module map, ADR links, resume bullet | [docs/architecture-details.md](docs/architecture-details.md) and [architecture/](architecture/high-level-architecture.md) |
| Test suites and concurrency/failure-path coverage | [docs/testing.md](docs/testing.md) |
| Architecture Decision Records (mint, idempotency, auth, KYC/outbox, Flyway/Postgres) | [docs/adr/](docs/adr/0001-payment-gated-mint-state-machine.md) |
| Database schema, flows, and operations deep dives | [architecture/entity_relationship.md](architecture/entity_relationship.md), [architecture/mint_request_flow.md](architecture/mint_request_flow.md), [architecture/kyc-submission-flow.md](architecture/kyc-submission-flow.md), [architecture/user-authentication-flow.md](architecture/user-authentication-flow.md), [architecture/deployment_architecture.md](architecture/deployment_architecture.md), [architecture/centralized-exception-handling-flow.md](architecture/centralized-exception-handling-flow.md) |

## Contributing

1. Use **JDK 21** and have Docker running (`docker info` must succeed for Testcontainers).
2. Run `./mvnw clean verify` before opening a pull request; CI runs the same command plus a clean `dev` startup check on pull requests to `main`.
3. Treat applied Flyway migrations as immutable once shared — add a new `V8__...sql` migration rather than editing an applied file.
4. Keep README and `architecture/` claims tied to real code, ports, and test runs, and avoid logging emails, OTP codes, document paths, or SAS URLs.

## License

There is **no `LICENSE` file** in this repository yet. Until one is added, default copyright applies; contact the repository owner before redistributing or reusing this code outside the repository. Build-tool details: [Spring Boot documentation](https://docs.spring.io/spring-boot/).
