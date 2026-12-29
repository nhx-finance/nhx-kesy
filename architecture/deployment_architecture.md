# Deployment, Configuration, CI/CD, and Observability Architecture

## Runtime and container topology

The deployable unit is a single Spring Boot 4.1.3 executable JAR (`artifactId` `nhx`, version `0.0.1-SNAPSHOT`, producing `target/nhx-0.0.1-SNAPSHOT.jar` and matched in CI/Docker by `target/nhx-*.jar`). Java 21 is required (`java.version` = `21` in `pom.xml`).

### Local Docker Compose (`docker-compose.yml`)

Compose contains **two services only**, with no top-level `version` field:

```yaml
services:
  postgres:
    image: postgres:16-alpine
    environment:
      POSTGRES_USER: nhxuser
      POSTGRES_PASSWORD: nhxpass
      POSTGRES_DB: nhxserver
    ports:
      - "${POSTGRES_HOST_PORT:-5433}:5432"
    volumes:
      - postgres_data:/var/lib/postgresql/data
    healthcheck:
      test: ["CMD-SHELL", "pg_isready -U $${POSTGRES_USER} -d $${POSTGRES_DB}"]
      interval: 5s
      timeout: 5s
      retries: 10
  mailhog:
    image: mailhog/mailhog:v1.0.1
    ports:
      - "1025:1025"
      - "8025:8025"
    healthcheck:
      test: ["CMD", "nc", "-z", "localhost", "1025"]
      interval: 5s
      timeout: 3s
      retries: 10
volumes:
  postgres_data:
```

- `postgres` is pinned `postgres:16-alpine` on host port `5433` by default (overridable via `POSTGRES_HOST_PORT`, container port always `5432`), persisted in named volume `postgres_data`, user `nhxuser`, password `nhxpass`, database `nhxserver`.
- `mailhog` is pinned `mailhog/mailhog:v1.0.1` with SMTP on `localhost:1025` and web UI on `http://localhost:8025`.
- Neither service sets a hardcoded `container_name` anymore. Docker Compose assigns project-prefixed container names (e.g. `<project>-postgres-1`, `<project>-mailhog-1`) so recreating this stack does not collide with stale fixed-name `nhxserver-*` containers from older compose files. Container names are not a stable API — refer to services by name (`postgres`, `mailhog`) via `docker compose` commands.
- Application itself runs on the host via `./mvnw spring-boot:run` (or `java -jar target/nhx-*.jar`) or in production on Azure App Service — `docker-compose.yml` does not define an application container service.

### Local `dev` startup data and mail flow

`application.yml` sets `spring.profiles.default: dev`, so no profile flag is required locally. `application-dev.yml` supplies:

- `spring.datasource.url: jdbc:postgresql://${DB_HOST:localhost}:${DB_PORT:5433}/${DB_NAME:nhxserver}` with `DB_USERNAME: nhxuser`, `DB_PASSWORD: nhxpass`.
- Mail host `localhost`, port `1025` (`MAIL_PORT` overridable), empty username/password, SMTP auth `false`, STARTTLS `enable: false` and `required: false`.
- `app.cors.allowed-origins: http://localhost:3000,https://www.nhx.finance,https://nhx.finance,https://admin.nhx.finance` (so local browser SPA on port 3000 works in `dev` only).
- `app.mint.network: hedera-testnet` (`APP_MINT_NETWORK` overridable), `app.mint.reconciliation-enabled: false`, `app.outbox.enabled: true`.

Startup sequence in every environment (including local `dev`):

1. Spring context creates DataSource from profile properties.
2. **Flyway runs before JPA EntityManagerFactory initialization** (`spring-boot-starter-flyway` + `flyway-database-postgresql`): on empty schema applies V1–V7 (creating all **15** application tables); on non-empty non-Flyway schema uses `spring.flyway.baseline-on-migrate=true` and `baseline-version=1` to record baseline version 1 and apply **V2–V7**. `V7` creates `kyc_storage_cleanup_tasks`. `LegacyMigrationIntegrationTest` proves this V1 baseline -> V2–V7 path on a populated legacy V1 schema with `flyway.validate()` and invariants.
3. Hibernate starts and runs `spring.jpa.hibernate.ddl-auto: validate` — it only verifies mappings match existing tables/columns and never creates or alters tables. `spring.jpa.open-in-view: false` and `hibernate.jdbc.time_zone: UTC` are set in `application.yml`.
4. Configuration properties binding and storage/security beans initialize:
   - `OtpProperties`: non-blank `hash-pepper` < 32 chars throws `IllegalArgumentException` (fails startup); null/blank uses local default. In `prod`, `OtpPepperProdGuard` (`@Profile("prod")`) additionally fails startup if the pepper is blank or equals the local dev default (`OtpPepperProdGuardTest`).
   - `LocalFileStorageService` `@Profile({"dev", "local", "test"})` creates `storage.local.base-path` (`./target/kyc-storage` default, `STORAGE_LOCAL_PATH` override) on bean construction.
   - `AzureBlobConfig` and `AzureBlobStorageService` are both `@Profile("prod")` and create `BlobContainerClient` from shared key credentials (`spring.autoconfigure.exclude` excludes Azure Spring Blob auto-configuration — only the explicit `BlobContainerClient` bean is used).
   - `HederaMirrorNodeAccountVerifier` constructor resolves mirror network from `app.wallet.mirror-network` (non-blank -> `WalletAddressNormalizer.normalizeNetwork`, else URL name inference), throwing `IllegalArgumentException` at startup if neither resolves a network.
   - `KycScannerConfig` `@Bean @ConditionalOnMissingBean(MalwareScanner.class)`: if `prod` is in active profiles and `app.kyc.allow-unscanned` (`ALLOW_UNSCANNED_KYC`, default `false`) is `false`, throws `IllegalStateException` and **fails startup** unless a custom `MalwareScanner` bean satisfies `@ConditionalOnMissingBean`. Non-prod profiles return `PassThroughMalwareScanner` (no AV scan).
5. Embedded web server starts (default port `8080`, `SERVER_PORT` env overrides). Scheduled workers start via `@EnableScheduling` on `NhxkesyApplication`:
   - `NotificationOutboxRelay` (`app.outbox.enabled` default `true`, fixed delay `app.outbox.poll-interval` default `5s`).
   - `RevokedAccessTokenCleaner` (`app.auth.cleanup-enabled` default true via `matchIfMissing=true`, fixed delay `app.auth.cleanup-interval-ms` default `3600000` ms = 1 hour).
   - `MintReconciliationScheduler` (`app.mint.reconciliation-enabled=true` only — prod default `true`, dev/test default `false`, interval `app.mint.reconciliation-interval` default `30s`) — also handles payment-window expiry and unknown/`PENDING` outcome timeouts.
   - `KycStorageCleanupScheduler` (`app.kyc.cleanup-enabled` default `true` via `matchIfMissing=true`, `false` in `application-test.yml`, fixed delay `app.kyc.cleanup-interval` default `60s`) — calls `KycStorageCleanupService.processBatch()` to retry durable orphan KYC object deletions.

## Profile comparison

| Concern | `dev` (and default profile) | `test` | `prod` |
|---|---|---|---|
| Datasource | Compose Postgres `localhost:5433/nhxserver` (`nhxuser`/`nhxpass`) | Placeholder URL in `application-test.yml` overridden by Testcontainers `@ServiceConnection` `PostgreSQLContainer("postgres:16-alpine")` for `BaseIntegrationTest` subclasses | `jdbc:postgresql://${DB_HOST}:${DB_PORT}/${DB_NAME}` |
| Flyway / `ddl-auto` | Flyway V1–V7, `validate` | Flyway V1–V7 on Testcontainers Postgres, `validate` | Flyway V1–V7, `validate` |
| KYC storage | `LocalFileStorageService` in `./target/kyc-storage` | `LocalFileStorageService` in `./target/test-kyc-storage` | `AzureBlobStorageService` (`AzureBlobConfig` container client) |
| KYC malware scanner | Pass-through fallback allowed (no AV scan) unless custom `MalwareScanner` bean provided | Pass-through fallback allowed (tests use fixtures/mocked beans) | `KycScannerConfig` fails startup without a real `MalwareScanner` bean unless `ALLOW_UNSCANNED_KYC=true` (`app.kyc.allow-unscanned`, default `false`) explicit opt-in |
| KYC cleanup scheduler | Enabled (`app.kyc.cleanup-enabled: true`, interval `60s` default) | Disabled (`app.kyc.cleanup-enabled: false` in `application-test.yml`) | Enabled (default `true`), interval `app.kyc.cleanup-interval` default `60s` |
| SMTP | `localhost:1025`, auth false, STARTTLS false | `localhost:1025` in YAML (outbox `enabled: false` in `application-test.yml` so relay not scheduled) | `${MAIL_HOST:smtp.gmail.com}` `${MAIL_PORT:587}`, `MAIL_USERNAME`/`MAIL_PASSWORD`, auth true, STARTTLS enable & required true; mail health indicator disabled |
| JWT secret | `${JWT_SECRET:local-dev-jwt-secret-key-at-least-32-bytes-long}` | Literal test secret in `application-test.yml` | Required `${JWT_SECRET}` (>=32 UTF-8 bytes enforced by `JwtTokenProvider`) |
| JWT cookie `Secure` | `${COOKIE_SECURE:false}` (`false`) | `false` | Literal `true` in `application-prod.yml` |
| Mint network | `hedera-testnet` | `hedera-testnet` | `${APP_MINT_NETWORK:hedera-mainnet}` |
| Mint reconciliation scheduler | `false` | `false` | `true` |
| Outbox relay | `true` | `false` | `true` |
| Wallet mirror URL and network | URL `https://testnet.mirrornode.hedera.com`, `mirror-network: hedera-testnet` (`HEDERA_MIRROR_NETWORK` override) | URL `http://localhost:1`, explicit `mirror-network: hedera-testnet` | URL `https://mainnet-public.mirrornode.hedera.com`, `mirror-network: ${HEDERA_MIRROR_NETWORK:hedera-mainnet}` |
| CORS allowed origins | `application-dev.yml`: `http://localhost:3000` + 3 HTTPS origins | `CorsProperties` / base `application.yml` defaults if `CORS_ALLOWED_ORIGINS` unset: 3 HTTPS origins | Only the 3 HTTPS origins by default (`https://www.nhx.finance`, `https://nhx.finance`, `https://admin.nhx.finance`) unless `CORS_ALLOWED_ORIGINS` set |
| Azure / mail / secret placeholders | Local defaults, no external cloud needed | Local test values, external URLs pointed at `http://localhost:1` | Fails fast if required placeholders below are unresolved or startup guards fail |

CORS is bound via `CorsProperties` (`@ConfigurationProperties(prefix = "app.cors")` record with `List<String> allowedOrigins`): if `allowedOrigins` is null or empty, compact constructor falls back to the three HTTPS origins (`https://www.nhx.finance`, `https://nhx.finance`, `https://admin.nhx.finance`). `SecurityConfig.corsConfigurationSource()` calls `configuration.setAllowedOrigins(corsProperties.allowedOrigins())`, `setExposedHeaders(List.of("X-Trace-Id"))`, allowed methods `GET, POST, PUT, DELETE, OPTIONS, PATCH`, allowed headers `*` (`List.of("*")`), `allowCredentials(true)`, `maxAge(3600L)`. `CORS_ALLOWED_ORIGINS` binds comma-separated values to the list via Spring's property conversion (e.g. `CORS_ALLOWED_ORIGINS=https://www.nhx.finance,https://admin.example.com`). `https://devnhx-finance.vercel.app` is not in any default list.

There is **no `application-local.yml`** file. Although `LocalFileStorageService` lists `"local"` in its `@Profile`, selecting only `--spring.profiles.active=local` bypasses `application-dev.yml` datasource settings. Use default `dev` locally.

## Production environment variable matrix (`application-prod.yml`)

Exact placeholders in `application-prod.yml` with **no default** (`${VAR}` — startup fails to resolve if missing): **16 variables**.

| Environment variable | YAML property / path | Notes and validation |
|---|---|---|
| `DB_HOST` | `spring.datasource.url` -> `${DB_HOST}` | PostgreSQL host |
| `DB_PORT` | `spring.datasource.url` -> `${DB_PORT}` | PostgreSQL port (e.g. `5432`) |
| `DB_NAME` | `spring.datasource.url` -> `${DB_NAME}` | Database name |
| `DB_PASSWORD` | `spring.datasource.password` -> `${DB_PASSWORD}` | `DB_USERNAME` defaults to `postgres` (`${DB_USERNAME:postgres}`) |
| `MAIL_USERNAME` | `spring.mail.username` -> `${MAIL_USERNAME}` | Also used as email `From` address by `OutboxEmailSender` when non-blank (otherwise `no-reply@nhx.finance`) |
| `MAIL_PASSWORD` | `spring.mail.password` -> `${MAIL_PASSWORD}` | SMTP auth/STARTTLS required in `prod` |
| `STORAGE_CONTAINER_NAME` | `spring.cloud.azure.storage.blob.container-name` -> `${STORAGE_CONTAINER_NAME}` | Must exist in the specified storage account |
| `STORAGE_ACCOUNT_NAME` | `spring.cloud.azure.storage.blob.account-name` -> `${STORAGE_ACCOUNT_NAME}` | Builds endpoint `https://<account>.blob.core.windows.net` |
| `STORAGE_ACCOUNT_KEY` | `spring.cloud.azure.storage.blob.account-key` -> `${STORAGE_ACCOUNT_KEY}` | `StorageSharedKeyCredential` key |
| `JWT_SECRET` | `jwt.secret` -> `${JWT_SECRET}` | Must be at least **32 UTF-8 bytes** (`JwtTokenProvider.init()` throws `IllegalStateException` otherwise) |
| `APP_BASE_URL` | `app.base-url` -> `${APP_BASE_URL}` | Frontend base URL used to build links in emails |
| `APP_SUPPORT_EMAIL` | `app.support-email` -> `${APP_SUPPORT_EMAIL}` | Support email in templates |
| `ADMIN_NOTIFICATION_EMAIL` | `app.admin-email` -> `${ADMIN_NOTIFICATION_EMAIL}` and `admin.notification.email` -> `${ADMIN_NOTIFICATION_EMAIL}` | Recipient for `KYC_SUBMITTED_ADMIN` outbox emails |
| `OTP_HASH_PEPPER` | `app.otp.hash-pepper` -> `${OTP_HASH_PEPPER}` | `OtpProperties` throws `IllegalArgumentException` if non-blank length < 32 (startup fails fast). Never leave empty/blank: blank falls back to known local default. Set non-blank **>=32 high-entropy chars** and keep stable while outbox OTP ciphertext exists In `prod`, `OtpPepperProdGuard` (`@Profile("prod")`) additionally fails startup if the pepper is blank or equals the local dev default (`OtpPepperProdGuardTest`). |
| `SDK_URL` | `sdk.url` -> `${SDK_URL}` | External token issuance SDK base URL (`AdminMintService`) |
| `SDK_API_KEY` | `sdk.sdk-api-key` -> `${SDK_API_KEY}` | Bearer token for SDK requests |

**Non-YAML startup requirement in `prod`:** besides these 16 env vars, `KycScannerConfig` requires a real `MalwareScanner` bean on the classpath/context OR explicit risk-acceptance opt-in `ALLOW_UNSCANNED_KYC=true`. A plain container configured only with the 16 env vars and default unscanned behavior will fail fast at startup (`IllegalStateException`).

Defaulted `prod` / shared variables worth reviewing:

| Variable / property | Prod effective default | Notes |
|---|---|---|
| `ALLOW_UNSCANNED_KYC` | `false` (`app.kyc.allow-unscanned` `${ALLOW_UNSCANNED_KYC:false}`) | Keep `false` with a real scanner bean. `true` explicitly accepts running `prod` with no AV malware scanning on pass-through fallback. |
| `DB_USERNAME` / `MAIL_HOST` / `MAIL_PORT` | `postgres` / `smtp.gmail.com` / `587` | `MAIL_PASSWORD` and `MAIL_USERNAME` remain required no-default. |
| `APP_NAME` / `APP_DOMAIN` / `APP_MINT_NETWORK` | `NHX KESY` / `nhx.finance` / `hedera-mainnet` | `APP_MINT_NETWORK` must match `HEDERA_MIRROR_NETWORK`. |
| `HEDERA_MIRROR_NETWORK` (`app.wallet.mirror-network`) | `${HEDERA_MIRROR_NETWORK:hedera-mainnet}` in `application-prod.yml` -> `hedera-mainnet` | Always enforced against wallet challenge network; set explicitly for custom proxy mirror URLs. |
| `HEDERA_MIRROR_NODE_URL` | `https://mainnet-public.mirrornode.hedera.com` | Mirror Node HTTP base URL (connect timeout 5s, read timeout 10s). |
| `CORS_ALLOWED_ORIGINS` (`app.cors.allowed-origins`) | `https://www.nhx.finance,https://nhx.finance,https://admin.nhx.finance` (from `application.yml`, not overridden in `application-prod.yml`) | Comma-separated origins. `dev` uses literal value `http://localhost:3000,...` in `application-dev.yml`, and OS env `CORS_ALLOWED_ORIGINS` binds `app.cors.allowed-origins` via relaxed binding with environment-variable precedence over packaged YAML (including profile YAML) in Spring Boot. `X-Trace-Id` is always exposed via CORS `exposedHeaders`. |
| `MULTISIG_API_URL` (`multisig.api.url`) | `http://localhost:8082` (from `application.yml` `${MULTISIG_API_URL:http://localhost:8082}`) | `application-prod.yml` no longer defines `multisig.api.url` — placeholder inherits base default. `UnsignedTransactionService` is not called by controllers/mint flow anyway. `ACCOUNT_ID` default blank (`${ACCOUNT_ID:}`), `MULTISIG_NETWORK` default `mainnet` in prod. |
| `PAYMENT_WEBHOOK_SECRET` | Empty (`${PAYMENT_WEBHOOK_SECRET:}`) — webhook disabled (503) | Set strong random secret to enable automated HMAC payment confirmation; manual `ADMIN` confirmation works without it. |
| `ACCESS_TOKEN_EXPIRY` / `REFRESH_TOKEN_EXPIRY` | `15m` / `7d` | `Duration` with `@DurationUnit(MILLIS)` — numeric strings bind as ms; prefer `15m`/`7d` duration strings. |
| `COOKIE_SAME_SITE` | `Lax` | `jwt.cookie-secure` is literal `true` in `prod` (independent of `COOKIE_SECURE`). |
| `app.kyc.cleanup-enabled` / `app.kyc.cleanup-interval` | `true` (in `application.yml`) / `60s` (`@Scheduled` placeholder default) | Env relaxed binding e.g. `APP_KYC_CLEANUP_ENABLED` and `APP_KYC_CLEANUP_INTERVAL` (neither has an explicit `${...}` placeholder in YAML, so set via Spring relaxed binding env names or external config file). |
| `sdk.connect-timeout`, `sdk.read-timeout`, `sdk.status-path`, `sdk.idempotency-guaranteed` | `5s`, `20s`, `/api/operations/{key}`, `false` | Set via Spring relaxed binding or external config (`SDK_URL` and `SDK_API_KEY` have explicit prod placeholders). Keep `idempotency-guaranteed=false` until SDK idempotency verified. |

## Dockerfile and container image deployment

`Dockerfile` is multi-stage and runs the final container as a non-root user. The Maven `package` step below is **packaging-only** (tests are gated by CI and `deploy.yml` `./mvnw -B clean verify`):

```dockerfile
FROM maven:3.9.11-eclipse-temurin-21 AS build
WORKDIR /workspace
COPY pom.xml mvnw ./
COPY .mvn .mvn
COPY src src
RUN mvn -B -DskipTests package

FROM eclipse-temurin:21-jre-alpine
WORKDIR /app
RUN addgroup -S app && adduser -S -G app app
COPY --from=build /workspace/target/nhx-*.jar /app/app.jar
RUN chown app:app /app/app.jar
USER app
ENV SPRING_PROFILES_ACTIVE=prod
EXPOSE 8080
HEALTHCHECK --interval=30s --timeout=5s --start-period=45s --retries=3 \
    CMD wget -qO- http://127.0.0.1:8080/actuator/health >/dev/null 2>&1 || exit 1
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=75", "-jar", "/app/app.jar"]
```

Facts about this image build:

- Base images: builder `maven:3.9.11-eclipse-temurin-21` and runtime `eclipse-temurin:21-jre-alpine` (JRE, smaller attack surface than JDK). Non-root Alpine user `app` created via `addgroup -S app` and `adduser -S -G app app`; `USER app` is set before runtime.
- `RUN mvn -B -DskipTests package` is the **packaging-only image build step** — tests are skipped inside the Docker layer build to avoid running Testcontainers inside the image builder without Docker-in-Docker. **Tests are not skipped for delivery**: both CI (`ci.yml` `verify`) and deployment (`deploy.yml` `build`) run `./mvnw -B clean verify` with tests fully enabled and fail on test failures. If promoting container images built by `docker build`, always build and push the image only from a pipeline stage that first ran `./mvnw -B clean verify`.
- `.dockerignore` excludes `target/`, `.git/`, `.github/`, `.idea/`, `*.iml`, `architecture/`, and `docs/` from the context (Dockerfile still copies `src` explicitly).
- `SPRING_PROFILES_ACTIVE=prod` is baked into the container default; overrides via environment at `docker run`/`docker service`/App Service settings are possible but then Azure-specific beans switch by profile accordingly (`prod` required for Azure storage).
- Built-in Docker `HEALTHCHECK` polls `http://127.0.0.1:8080/actuator/health` (public `permitAll` endpoint), which requires no auth headers or cookies.

## CI workflow (`.github/workflows/ci.yml`)

Triggers: push to `main`, PR targeting `main`, manual `workflow_dispatch`. `permissions: contents: read`. Concurrency group `ci-${{ github.workflow }}-${{ github.ref }}` with `cancel-in-progress: true` (new push to same branch/PR cancels superseded CI runs).

```mermaid
flowchart LR
    subgraph CI["GitHub Actions: CI"]
        V["Job verify (JDK 21 temurin, 30m timeout): ./mvnw -B clean verify -> Testcontainers postgres:16-alpine + JaCoCo -> upload verified-app-jar (target/nhx-*.jar) and test-reports artifact"]
        S["Job dev-startup-smoke (needs: verify, 10m timeout): download verified-app-jar -> docker compose up -d --wait postgres mailhog -> run jar with SPRING_PROFILES_ACTIVE=dev SERVER_PORT=18080 DB_HOST=127.0.0.1 DB_PORT=5433"]
        V -->|artifact verified-app-jar| S
        S --> H["Poll GET http://127.0.0.1:18080/actuator/health until status UP (up to 60x2s)"]
        H --> C["Assert GET /api/user -> HTTP 401 body has code and traceId; GET /v3/api-docs -> HTTP 200 (curl -fsS)"]
        C --> Cleanup["Always: kill app PID, print last 120 log lines, docker compose down -v"]
    end

    subgraph DeployWF["Manual workflow: deploy.yml"]
        B["Job build (JDK 21 temurin, 30m timeout): ./mvnw -B clean verify (tests NEVER skipped) -> upload java-app-{run_id}"]
        D["Job deploy (needs: build, 20m timeout): download exact verified JAR -> azure/webapps-deploy@v3 slot Production"]
        B --> D
    end

    D --> AppNhxkesy["Azure Web App 'nhxkesy' (Production slot) secret AZUREAPPSERVICE_PUBLISHPROFILE_EBD4A1E110F244EF9ABDA1988A6A4E7D"]
    D --> AppNhx["Azure Web App 'nhx' (Production slot) secret AZUREAPPSERVICE_PUBLISHPROFILE_10E9705780874278A413D4E1B7093A68"]
```

`dev-startup-smoke` specifically proves the documented `dev` defaults boot cleanly against compose Postgres and MailHog without Azure or real external secrets (uses `SPRING_PROFILES_ACTIVE=dev` overriding Dockerfile/defaults context via `java -jar` on runner, port `18080`, `DB_HOST=127.0.0.1`, `DB_PORT=5433`), Flyway migrates the fresh compose DB, and security entry point returns RFC 7807 JSON.

## Manual deployment workflow (`.github/workflows/deploy.yml`)

- Trigger: **`workflow_dispatch` only** with required choice input `app_name` (`options`: `nhxkesy` or `nhx`). It does **not** auto-deploy on `git push`.
- Concurrency: group `azure-deploy-${{ github.event.inputs.app_name }}`, `cancel-in-progress: false` (serializes production deploys per target app and never aborts an in-progress deployment mid-publish).
- `permissions: contents: read`.
- Job `build`:
  - `ubuntu-latest`, `timeout-minutes: 30`, `actions/setup-java@v4` JDK 21 temurin with Maven cache.
  - Runs `./mvnw -B clean verify` (`Clean verify (tests gate deployment)`). Tests are never skipped; a failing unit, integration, or concurrency test blocks artifact publication and deployment.
  - Uploads artifact named `java-app-${{ github.run_id }}` containing `target/nhx-*.jar` with `if-no-files-found: error`.
- Job `deploy` (`needs: build`, `ubuntu-latest`, `timeout-minutes: 20`):
  - Downloads artifact `java-app-${{ github.run_id }}` (deploys the exact JAR that passed `verify`, avoiding a second unverified rebuild).
  - Uses `azure/webapps-deploy@v3` with `package: '*.jar'` and `slot-name: 'Production'`:
    - Step gated `if: github.event.inputs.app_name == 'nhxkesy'`: `app-name: 'nhxkesy'`, `publish-profile: ${{ secrets.AZUREAPPSERVICE_PUBLISHPROFILE_EBD4A1E110F244EF9ABDA1988A6A4E7D }}`.
    - Step gated `if: github.event.inputs.app_name == 'nhx'`: `app-name: 'nhx'`, `publish-profile: ${{ secrets.AZUREAPPSERVICE_PUBLISHPROFILE_10E9705780874278A413D4E1B7093A68 }}`.

Why manual deploys replaced two auto-push workflows: previously separate workflows (`main_nhx.yml` and `main_nhxkesy.yml`, removed from `.github/workflows/`) could auto-publish on push. A single commit pushed to the repo must not be blindly published to both Azure Web Apps `nhx` and `nhxkesy` simultaneously without choosing the intended target and running the full test gate first. With `workflow_dispatch`, the operator explicitly selects `app_name`, one verified build runs, and only that app's conditional step executes with its own publish-profile secret.

**Boundary of `deploy.yml`:** `azure/webapps-deploy@v3` publishes the application package to an existing Web App's `Production` slot. It does not set App Service application settings (`DB_*`, `JWT_SECRET`, `SDK_*`, Azure Storage keys, SMTP credentials) or provision PostgreSQL / Blob containers / networking. Those settings and Azure resources must be provisioned and configured separately in Azure before the deployed `prod` application can start. Publish-profile secrets must be rotated in GitHub Actions secrets if ever exposed.

## Security scanning workflow (`.github/workflows/security.yml`)

Summary for deployment security gates (full details in README):

- PR dependency review (`actions/dependency-review-action@v4`, `fail-on-severity: high`) on PRs.
- TruffleHog secret scan pinned to commit `3dc82c45120c916f3c5bbc5d56f4a75bbb70cb47` with `--only-verified` over the pushed/PR commit range on push/PR/manual runs.
- CycloneDX SBOM `2.9.3` generating and uploading `target/bom.json`.
- Docker build + Trivy `v0.36.0` image scan failing (`exit-code: '1'`) on fixable HIGH/CRITICAL findings (`severity: CRITICAL,HIGH`, `ignore-unfixed: true`).
- Weekly (Mondays 04:23 UTC, cron `23 4 * * 1`) and manually triggered OWASP dependency check `13.1.0` with `-DfailBuildOnCVSS=7` and HTML report upload.

## Health probes and observability

### Actuator exposure and authorization

`application.yml` management config:

```yaml
management:
  health:
    mail:
      enabled: false
  endpoints:
    web:
      exposure:
        include: health,info,metrics,prometheus
  endpoint:
    health:
      probes:
        enabled: true
```

- `management.endpoint.health.probes.enabled: true` enables Kubernetes/App Service style probe groups (`/actuator/health/liveness` and `/actuator/health/readiness` — both match `/actuator/health/**` `permitAll` rule).
- `GET /actuator/health` and `GET /actuator/health/**` and `GET /actuator/info` are public (`permitAll`). `management.health.mail.enabled: false` explicitly disables the mail health indicator, so an async outbox SMTP outage never flips public `/actuator/health` (or readiness/liveness probes) to `DOWN`. Other default indicators such as `db` (PostgreSQL DataSource health check) and `diskSpace` still contribute. `Dockerfile` `HEALTHCHECK` and `ci.yml` smoke job both poll `/actuator/health` — because mail is not a health contributor, local dev or smoke startup with MailHog hiccups won't fail health while outbox delivery failures surface via `nhx.notification.outbox.dead` metrics/logs instead.
- All other `/actuator/**` paths require `hasRole('ADMIN')` (`ROLE_ADMIN`) per `SecurityConfig`. That includes:
  - `GET /actuator/metrics` and `GET /actuator/metrics/{meterName}`
  - `GET /actuator/prometheus`
  Access them with an `ADMIN` session cookie (GET is CSRF-safe) or `Authorization: Bearer <admin-jwt>`. Unauthenticated requests get `401` `application/problem+json` and non-admin authenticated requests get `403`.

### Trace IDs and MDC log pattern

- `TraceIdFilter` runs at high precedence, validates incoming `X-Trace-Id` (`^[A-Za-z0-9-]{16,64}$`) or generates a 32-hex UUID, puts `traceId` into SLF4J MDC, sets response header `X-Trace-Id` on all responses (including error JSON), and removes MDC key in `finally`.
- `logging.pattern.level` in `application.yml` is `"%5p [traceId=%X{traceId:-}]"` (so log lines carry `[traceId=...]`).
- Audit tables `mint_audit_events` and `kyc_audit_events` persist `trace_id` (truncated to 64 chars), linking database audit history with HTTP request logs.
- `server.forward-headers-strategy: framework` in `application.yml` means forwarded client scheme/host headers from a trusted front proxy are applied by Spring's framework handler — deploy behind a controlled ingress that sanitizes `X-Forwarded-*` headers rather than exposing the app directly to spoofed forwarding headers.
- Log levels in `application.yml`: `com.javaguy.nhx: INFO`, `org.springframework.security: INFO` (can be overridden via standard `LOGGING_LEVEL_*` relaxed binding if debugging). `application-test.yml` lowers Spring Security logging to WARN and Hibernate to OFF for tests.

### Prometheus and Micrometer metrics

`pom.xml` includes `io.micrometer:micrometer-registry-prometheus` (runtime scope) alongside `spring-boot-starter-actuator`. Metrics are exposed at `GET /actuator/prometheus` (**ADMIN-only**). Note Prometheus exposition naming converts Micrometer dots to underscores (for example `nhx.mint.pending` gauge is exposed as a Prometheus metric named like `nhx_mint_pending`).

#### Active database gauges (`FinancialDatabaseMetrics`, implements `MeterBinder`)

`FinancialDatabaseMetrics` registers five JDBC-backed gauges via `JdbcTemplate` that query PostgreSQL live at scrape time (on `DataAccessException` return `Double.NaN` rather than failing the scrape):

| Micrometer meter name | Description | SQL count condition |
|---|---|---|
| `nhx.mint.pending` | Mint requests awaiting payment or approval | `mints.status IN ('REQUESTED', 'PAYMENT_PENDING', 'PAYMENT_CONFIRMED', 'APPROVED')` |
| `nhx.mint.in_flight` | Mint requests submitted to chain with pending confirmation | `mints.status IN ('MINT_SUBMITTED', 'TRANSFER_SUBMITTED')` |
| `nhx.mint.reconciliation_required` | Mint requests held for manual reconciliation | `mints.status = 'RECONCILIATION_REQUIRED'` |
| `nhx.notification.outbox.pending` | Outbox notifications awaiting delivery | `notification_outbox.status IN ('PENDING', 'PROCESSING')` |
| `nhx.notification.outbox.dead` | Outbox notifications dead-lettered after max attempts | `notification_outbox.status = 'DEAD'` |

#### Delivery counter (`FinancialMetrics`)

`FinancialMetrics` emits `nhx.notification.outbox.deliveries` tagged by `status` (`sent`, `pending`, or `dead`). `NotificationOutboxRelay` is the production caller: it records `sent` on successful sends and the resulting `pending`/`dead` status after failed attempts. The five `FinancialDatabaseMetrics` gauges listed above are active on every scrape via `MeterBinder` auto-registration, and Actuator/Micrometer also exposes standard JVM, process, Hikari pool, and HTTP server metrics.

## Production deployment checklist

1. Provision PostgreSQL 16 (compatible with V1–V7 schema and `NUMERIC`/`TIMESTAMPTZ` types) and a private Azure Blob container; disable public blob/container access on Azure Storage. Flyway migrates V1–V7 and Hibernate runs `ddl-auto: validate`.
2. Set all **16** no-default `prod` environment variables listed above in Azure Web App configuration (or your container platform secret store), plus `PAYMENT_WEBHOOK_SECRET` if using automated webhook payment confirmations. Use strong `JWT_SECRET` (>=32 UTF-8 bytes) and non-blank `OTP_HASH_PEPPER` (>=32 chars — blank values fall back to dev default and non-blank short values fail startup). In `prod`, `OtpPepperProdGuard` (`@Profile("prod")`) additionally fails startup if the pepper is blank or equals the local dev default (`OtpPepperProdGuardTest`).
3. Configure malware scanning for prod: register a real `MalwareScanner` bean in your deployment packaging (e.g. ClamAV/Defender integration) so `KycScannerConfig` fallback is not created. Keep `ALLOW_UNSCANNED_KYC=false` unless management explicitly accepts unscanned uploads via `ALLOW_UNSCANNED_KYC=true` (startup fails fast without scanner bean and without that flag). Enforce DB/disk encryption at rest and least-privilege access because KYC `document_number` and names are stored in plaintext.
4. Verify `DB_*` settings and rehearse Flyway upgrade on a staging copy of any pre-existing database (especially legacy databases that baseline at V1 and apply V2–V7, covered by `LegacyMigrationIntegrationTest` patterns). Never run Flyway clean on production. Keep `app.kyc.cleanup-enabled=true` in prod and monitor `kyc_storage_cleanup_tasks` backlog/oldest `next_attempt_at` rows operationally.
5. Confirm the external SDK response contract with the SDK operator before cutover: explicit POST `status` values (`CONFIRMED`/`COMPLETED`/`SUCCESS`/`SUCCEEDED`, pending/failed sets), explicit txId fields (`transactionId`, `transaction_id`, `hash`, `txHash`, `transactionHash` — not generic `id`), MINT token amount in `amount` on POST (and `amount`/`tokenAmount`/`tokensAmount` on status lookup), and `sdk.status-path` returning `status`/`operationStatus`/`state`. Keep `sdk.idempotency-guaranteed=false` unless idempotency is verified. Set `APP_MINT_NETWORK` and `HEDERA_MIRROR_NETWORK` to the same network (`hedera-mainnet` or `hedera-testnet`).
6. Run `./mvnw -B clean verify` (or trigger CI `verify`) and manually run `Deploy to Azure Web App` selecting the single intended target (`nhx` or `nhxkesy`). Verify CORS defaults match your frontend origins (default 3 HTTPS origins, `X-Trace-Id` exposed) and adjust `CORS_ALLOWED_ORIGINS` only if needed.
7. Verify `GET /actuator/health` returns `"status":"UP"` (mail indicator disabled so SMTP outages do not fail probes; DB indicator still checked), confirm protected endpoints return `401` problem JSON, and scrape `/actuator/prometheus` with `ADMIN` credentials to monitor `nhx.mint.reconciliation_required`, `nhx.mint.in_flight`, and `nhx.notification.outbox.dead` gauges.
