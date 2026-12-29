# User Authentication and Session Flow

## Overview

`AuthController` (`/api/auth`) and `AuthService` implement cookie-based JWT sessions backed by PostgreSQL state. Tokens are never returned in JSON response bodies.

- **Access tokens:** HS256-signed JWTs (`JwtTokenProvider`) with claims `sub` (user UUID string), `jti` (random UUID), `token_type` = `"access"`, `ver` (`users.token_version`), `iat`, `exp` (`now + jwt.access-token-expiry`, default `15m`). Delivered only in `accessToken` cookie (`HttpOnly`, `Path=/`).
- **Refresh tokens:** opaque 32-byte random strings encoded Base64url without padding (`JwtTokenProvider.generateRefreshToken`), delivered only in `refreshToken` cookie (`HttpOnly`, `Path=/api/auth`, lifetime `jwt.refresh-token-expiry`, default `7d`). Only the SHA-256 hex hash is stored in `refresh_tokens.token`.
- **Session JSON body (`AuthSessionResponse`):** `{"userId": "<uuid>", "expiresIn": 900, "role": "INSTITUTIONAL_USER", "tokenType": "Cookie"}` where `expiresIn` is `accessTokenExpiry.toSeconds()`.
- **Authorities:** `UserPrincipal.create(User)` uses `user.getRole().getAuthorities()`, granting a single `ROLE_<enum>` authority per `UserRole` (`INSTITUTIONAL_USER`, `MINT_APPROVER`, `MINT_EXECUTOR`, `KYC_REVIEWER`, `ADMIN`).
- **Passwords:** BCrypt (`BCryptPasswordEncoder`) stored in `users.password_hash`.

## Cookie and CSRF contract

`SecurityConfig` uses stateless session management (`SessionCreationPolicy.STATELESS`), CSRF enabled via `CookieCsrfTokenRepository.withHttpOnlyFalse()` (`headerName = X-XSRF-TOKEN`, default cookie name `XSRF-TOKEN`), and `CsrfTokenRequestAttributeHandler`.

- Cookies set by `JwtTokenProvider`:
  - Access cookie (`jwt.access-cookie-name` default `accessToken`): `HttpOnly=true`, `Secure = jwt.cookie-secure`, `SameSite = jwt.cookie-same-site` (default `Lax`), `Path=/`, `Max-Age = accessTokenExpiry.toSeconds()`.
  - Refresh cookie (`jwt.refresh-cookie-name` default `refreshToken`): `HttpOnly=true`, `Secure` same setting, `SameSite` same setting, `Path = jwt.refresh-cookie-path` (default `/api/auth`), `Max-Age = refreshTokenExpiry.toSeconds()`.
  - In `application.yml` `jwt.cookie-secure` binds `${COOKIE_SECURE:false}` (`false` locally); in `application-prod.yml` `cookie-secure` is literal `true`. The refresh cookie (`jwt.refresh-cookie-name` default `refreshToken`) is `HttpOnly`, `Secure` per setting, `SameSite` per setting, and has `Path = jwt.refresh-cookie-path` (`/api/auth`) with `Max-Age = refreshTokenExpiry.toSeconds()`. That path scope sends it to `/api/auth` routes (including `/refresh`, `/logout`, and `/csrf`, where it is ignored) and not to unrelated paths such as `/api/user`.
  - Clean cookies on logout and password reset reuse the exact same paths with `Max-Age=0` so browsers overwrite both cookies.
- CSRF exempt matchers in `SecurityConfig.csrf.ignoringRequestMatchers`:
  - `/api/auth/signup`
  - `/api/auth/login`
  - `/api/auth/verify-otp`
  - `/api/auth/forgot-password`
  - `/api/auth/reset-password`
  - `/api/auth/resend-otp`
  - `/api/newsletter/subscribe`
  - `/api/webhooks/payments/**`
- **CSRF required** on `/api/auth/refresh` and `/api/auth/logout` even though both have `permitAll` URL authorization rules (`POST` is not a safe HTTP method).
- URL `permitAll` auth matchers also include `/api/auth/csrf`, `/api/auth/refresh`, and `/api/auth/logout`. Any other endpoint not matched by public/admin rules falls into `.anyRequest().authenticated()`.
- Security filter handlers (outside DispatcherServlet) use `ProblemDetailWriter`:
  - `AuthenticationEntryPoint` -> `401` `application/problem+json` with `code = UNAUTHORIZED`, `detail = "Authentication is required to access this resource"`, `traceId`, `timestamp`, and `X-Trace-Id` header.
  - `AccessDeniedHandler` -> `403` with `code = CSRF_TOKEN_INVALID` when `accessDeniedException instanceof CsrfException`, else `403` `code = FORBIDDEN`.

## JWT request authentication flow (`JwtAuthenticationFilter`)

`JwtAuthenticationFilter` extends `OncePerRequestFilter` and runs before `UsernamePasswordAuthenticationFilter` in the Spring Security chain. It **never calls `AuthenticationManager`**.

```mermaid
flowchart TD
    Start["Incoming HTTP request"] --> T["TraceIdFilter sets MDC traceId and X-Trace-Id"]
    T --> JF{"JwtAuthenticationFilter: Bearer header present?"}
    JF -- "Yes (preferred)" --> Tok["Use Bearer token after prefix"]
    JF -- "No" --> CK{"accessToken cookie present?"}
    CK -- "Yes" --> Tok2["Use accessToken cookie value"]
    CK -- "No" --> Chain["Continue filter chain unauthenticated"]
    Tok --> Parse["JwtTokenProvider.parseAccessToken: HS256 signature, exp, token_type=access"]
    Tok2 --> Parse
    Parse --> Load["CustomUserDetailsService.loadUserById(subject UUID)"]
    Load --> Checks{"Principal non-null, isEnabled(), claims ver (default 0 if absent) == user.tokenVersion, jti not in RevokedAccessTokenRepository?"}
    Checks -- "All true" --> AuthOK["Set UsernamePasswordAuthenticationToken(UserPrincipal, authorities) in SecurityContextHolder"]
    Parse -. "JwtException / IllegalArgumentException / UsernameNotFoundException / Exception" .-> Clear["reject(): clear SecurityContext and log debug reason only"]
    Checks -- "Any false" --> Clear
    AuthOK --> Chain
    Clear --> Chain
    Chain --> CSRF{"CSRF filter (state-changing non-exempt requests)"}
    CSRF -- "Missing/invalid token" --> CSRF403["AccessDeniedHandler via ProblemDetailWriter -> 403 CSRF_TOKEN_INVALID"]
    CSRF -- "Valid or exempt or safe method" --> MVC["DispatcherServlet and URL / @PreAuthorize authorization"]
    MVC -- "Unauthenticated on protected route" --> EP["AuthenticationEntryPoint via ProblemDetailWriter -> 401 UNAUTHORIZED"]
    MVC -- "Authenticated but denied (@PreAuthorize AccessDeniedException)" --> GEH["GlobalExceptionHandler inside DispatcherServlet -> 403 FORBIDDEN"]
    MVC -- "Allowed" --> Ctrl["Controller executes"]
```

Key facts from the flow:

- `JwtTokenProvider` never touches repositories (`JwtTokenProvider` has only `JwtConfig` and its `SecureRandom`/signing key state). Refresh token storage and rotation belong to `AuthService` via `RefreshTokenRepository` and `RevokedAccessTokenRepository` for access denylist.
- `JwtAuthenticationFilter` catches token/user exceptions itself and calls `reject(reason)` which clears `SecurityContextHolder` and logs only at `debug` with a short reason (never token values). It then calls `filterChain.doFilter` so `/actuator/health` and other `permitAll` endpoints remain reachable even if a client sends a stale cookie, while protected endpoints get `401` from `AuthenticationEntryPoint`.

## Signup and OTP email delivery

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant AC as AuthController
    participant AS as AuthService
    participant OS as OtpService
    participant OB as NotificationOutboxService
    participant DB as PostgreSQL
    participant Relay as NotificationOutboxRelay
    participant Sender as OutboxEmailSender
    participant SMTP as SMTP / MailHog

    C->>AC: POST /api/auth/signup {email, password} (public, CSRF exempt)
    AC->>AS: signup(request)
    AS->>AS: normalizeEmail (lowercase, trim), check findByEmail (409 CONFLICT if present)
    AS->>DB: Insert users (BCrypt password_hash, role=INSTITUTIONAL_USER, enabled=false, email_verified=false, token_version=0) in @Transactional TX
    AS->>OS: sendOtp(email, EMAIL_VERIFICATION)
    OS->>DB: Check latest OTP resend-cooldown (60s) and max-per-hour (5/h); TooManyRequestsException rolls back signup TX (HTTP 429)
    OS->>DB: markUnusedAsUsed(email, purpose, now); insert otps row (otp_code = HMAC-SHA256 hash with pepper, used=false, expiry_time=now+10m, max_attempts=5)
    OS->>OB: enqueueOtp(email, rawCode, 10, EMAIL_VERIFICATION, "otp:" + otpId)
    OB->>DB: Insert notification_outbox row (event_type=OTP_EMAIL, payload_json {expiryMinutes}, sensitive_data = AES-GCM(rawCode), status=PENDING, max_attempts=8) — SAME TX
    OS-->>AS: OTP send TX complete
    AS-->>AC: user saved
    AC-->>C: HTTP 201 {"message":"OTP sent to email"}

    Note over Relay,SMTP: Asynchronous polling every app.outbox.poll-interval (default 5s)
    Relay->>DB: OutboxRelayTransactions.claimBatch() — SELECT ... FOR UPDATE SKIP LOCKED (limit 50, due PENDING or stale PROCESSING >120s), set status=PROCESSING, locked_at; commit
    Relay->>Sender: send(item) — decrypts sensitive_data with OutboxCipher (AES-GCM), renders Thymeleaf email-otp.html, sets deterministic Message-ID <outbox-{id}@nhx.finance>
    Sender->>SMTP: JavaMailSender.send outside DB transaction
    alt SMTP succeeds
        Relay->>DB: OutboxRelayTransactions.markSent(id): status=SENT, sent_at=now, sensitive_data=NULL (OTP wiped); commit
    else SMTP fails
        Relay->>DB: markFailure: attempts++, last_error=exception simple name, backoff min(900, 10 * 2^min(attempts,6)) seconds, status=PENDING or DEAD when attempts >= max_attempts (8); commit
    end
```

Important transaction notes:

- `signup` is `@Transactional` and `OtpService.sendOtp` uses `sendTransactionTemplate` with default propagation (`REQUIRED`), so user row, OTP hash row, and outbox row commit or roll back together. Rate-limit rejection on signup (`TooManyRequestsException` from OTP cooldown/hourly cap) therefore returns `429` and leaves no partial user row.
- For **forgot-password** and **resend-otp**, `AuthService` calls `otpService.sendOtp` inside its own `try/catch` that swallows `TooManyRequestsException` and logs it at debug — so cooldowns suppress delivery silently without changing HTTP 200. For `signup`, there is no surrounding catch, so rapid repeat signup attempts for an unverified existing email fail earlier at the duplicate-email check (`409` `CONFLICT`) anyway (existing unverified email already exists -> `409`).
- `OutboxCipher` derives its AES key from SHA-256 of `"nhx-outbox-aes:" + app.otp.hash-pepper` — the same pepper property used for OTP HMAC hashing, via domain-separated prefix for encryption vs HMAC key separation.

## Purpose-scoped OTP model (`OtpService`)

`OtpPurpose` has two exact enum values: `EMAIL_VERIFICATION` and `PASSWORD_RESET`. Both lookup and hashing bind `purpose`:

- `otp_code` column stores HMAC-SHA256 hex of `normalizedEmail + ":" + purpose.name() + ":" + rawCode` keyed by `app.otp.hash-pepper` (hex 64 chars in `VARCHAR(128)`). Plain OTP never persists in `otps`.
- Only one active unused code per `(email, purpose)`:
  - Before inserting a new code, `otpRepository.markUnusedAsUsed(email, purpose, now)` marks prior unused codes used.
  - PostgreSQL partial unique index `uk_otps_active_purpose ON otps (email, purpose) WHERE used = false` enforces uniqueness under races.
- Defaults from `OtpProperties` (`app.otp.*`): `expiry = 10m`, `maxAttempts = 5`, `resendCooldown = 60s`, `maxPerHour = 5`. Pepper validation in `OtpProperties` compact constructor: if `hashPepper` is null or blank (`isBlank()`), it substitutes the local default `"local-dev-only-otp-pepper-change-in-production"`; else if length < 32 it **throws `IllegalArgumentException`** (`app.otp.hash-pepper must be at least 32 characters`) failing startup. Never leave `OTP_HASH_PEPPER` empty in prod (empty is blank and falls back to local default) — set non-blank >=32 chars. Tested by `OtpPropertiesTest` (`shortNonBlankPepperFailsFastInsteadOfUsingKnownDevDefault`, `blankPepperUsesLocalDefaultAndStrongPepperKept`). In `prod`, `OtpPepperProdGuard` (`@Profile("prod")`) additionally fails startup if the pepper is blank or equals the local dev default (`OtpPepperProdGuardTest`).
- Consumption (`consumeOtp`) runs in `consumeTransactionTemplate` with `PROPAGATION_REQUIRES_NEW` and locks the row via `@Lock(PESSIMISTIC_WRITE)` on `findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc`:
  1. No unused row or null code -> returns false -> outer method throws `UnauthorizedException("Invalid or expired OTP")` (`401` `UNAUTHORIZED`).
  2. Already used, expired (`expiryTime.isAfter(now)` required), or `attemptCount >= maxAttempts` -> marks `used = true` and saves, returns false.
  3. Otherwise increments `attemptCount` and compares `hashOtp` with `MessageDigest.isEqual` (constant-time). On mismatch, marks `used = true` if attempts reached max, saves, returns false.
  4. On match: sets `used = true`, `usedAt = now`, saves, calls `markUnusedAsUsed` to clear any sibling unused rows for that email+purpose, and returns true.
  5. The `REQUIRES_NEW` transaction commits before `consumeOtp` throws `401` on failure — so failed attempts are never rolled back when the caller's outer transaction rolls back. Concurrent OTP submissions serialize on the locked row and at most one can succeed.

## Verify OTP and session issuance

`POST /api/auth/verify-otp` (`VerifyOtpRequest{email, otp}` — `@Email` and length exactly 6):

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant AC as AuthController
    participant AS as AuthService
    participant OS as OtpService
    participant OB as NotificationOutboxService
    participant TP as JwtTokenProvider
    participant DB as PostgreSQL

    C->>AC: POST /api/auth/verify-otp {email, otp}
    AC->>AS: verifyOtp(request) (@Transactional)
    AS->>OS: consumeOtp(email, EMAIL_VERIFICATION, otp) [REQUIRES_NEW commits independently]
    alt Invalid / expired / password-reset OTP used here
        OS-->>AS: consumed=false -> 401 UnauthorizedException (outer TX rolls back, attempt increment stays committed)
        AC-->>C: 401 application/problem+json code=UNAUTHORIZED
    else Valid EMAIL_VERIFICATION OTP
        OS-->>AS: consumed=true
        AS->>DB: findByEmail (404 if absent); if user.emailVerified already true -> ConflictException 409 (never re-issues session or re-enables)
        AS->>DB: Set emailVerified=true, enabled=true, verifiedAt=now(clock); save user
        AS->>OB: enqueueForUser WELCOME_EMAIL (dedupe "welcome:" + userId)
        AS->>TP: generateToken(userId, tokenVersion) -> HS256 JWT with ver and jti; generateRefreshToken() -> random opaque
        AS->>DB: Insert refresh_tokens (token = SHA-256 hex hash, new family_id UUID, expiry_date = now + refreshTokenExpiry, created_at = now)
        AS-->>AC: AuthResponse (internal holder with tokens)
        AC->>AC: buildSessionResponseWithCookies -> Set-Cookie accessToken (Path=/) and refreshToken (Path=/api/auth)
        AC-->>C: HTTP 200 AuthSessionResponse {userId, expiresIn, role, tokenType:"Cookie"} — NO tokens in JSON
    end
```

- A `PASSWORD_RESET` OTP will never pass `verifyOtp` because `consumeOtp` queries by `purpose = EMAIL_VERIFICATION` and includes `purpose.name()` in the HMAC hash input.
- If a user's email is already verified, re-verifying returns `409` `CONFLICT` — so `verifyOtp` cannot be used to re-enable an admin-disabled account.

## Login flow and rate limits

`POST /api/auth/login` -> `AuthService.login(request, httpRequest.getRemoteAddr())`:

```mermaid
flowchart TD
    L["login(request, clientIp)"] --> Norm["normalizeEmail (lowercase, trim)"]
    Norm --> RL["rateLimitService.checkLoginAllowed(email, clientIp)"]
    RL --> RLOK{"Allowed?"}
    RLOK -- "No (>=30 IP failures in 15m or >=5 email+IP failures in 10m)" --> TooMany["TooManyRequestsException -> HTTP 429 code TOO_MANY_REQUESTS"]
    RLOK -- "Yes" --> AM["authenticationManager.authenticate(UsernamePasswordAuthenticationToken(email, password))"]
    AM --> DAO["DaoAuthenticationProvider + CustomUserDetailsService.loadUserByUsername + BCryptPasswordEncoder matches + pre-auth enabled check"]
    DAO -- "BadCredentialsException / UsernameNotFoundException" --> RecF["recordLoginFailure(email, clientIp); throw UnauthorizedException -> 401 UNAUTHORIZED"]
    DAO -- "DisabledException (user.enabled=false)" --> ADis["catch DisabledException -> AccountDisabledException -> 403 ACCOUNT_DISABLED"]
    DAO -- "Authenticated UserPrincipal" --> DBU["Load User by id; check emailVerified (403 EMAIL_NOT_VERIFIED if false) and enabled (403 ACCOUNT_DISABLED if false)"]
    DBU --> ResetC["rateLimitService.resetLoginAttempts(email, clientIp) — clears email+IP bucket (IP bucket not cleared)"]
    DBU --> Last["user.lastLoginAt = now(clock); save"]
    Last --> Fam["createTokensForUser(user, new UUID familyId): JWT with ver=jti, SHA-256 hashed refresh row persisted"]
    Fam --> Resp["200 OK + Set-Cookie accessToken & refreshToken + AuthSessionResponse JSON"]
```

`RateLimitService` uses per-JVM Caffeine caches (`expireAfterWrite` bounds):

| Bucket | Limit and window | Behavior |
|---|---|---|
| `loginIpFailures` | `MAX_IP_FAILURES = 30`, Caffeine expiry 15 minutes | Checked before authentication on `checkLoginAllowed`; incremented on `BadCredentialsException`/`UsernameNotFoundException`; not cleared on login success. |
| `loginEmailIpFailures` | `MAX_EMAIL_IP_FAILURES = 5`, Caffeine expiry 10 minutes | Keyed by `email\|ip`; checked alongside IP bucket; reset on successful login for that `(email, IP)` pair. |
| `publicEmailFlowRequests` | `MAX_PUBLIC_FLOW_REQUESTS_PER_WINDOW = 30`, Caffeine expiry 15 minutes | Incremented on every `forgotPassword` and `resendVerificationOtp` request per remote IP before email lookup; throws `429` when count > 30. |

Scale-out caveat: login buckets are local Caffeine caches, so limits are per application instance (and per key/IP). Email-based OTP cooldown and hourly limits query PostgreSQL `otps` rows (`createdAt`) and are shared across instances.

Note `DisabledException` handling: `CustomUserDetailsService` populates `UserPrincipal.enabled` from `user.isEnabled()` and `DaoAuthenticationProvider` default pre-authentication checks reject disabled users with `DisabledException`. For freshly signed-up users (`enabled=false` until `verifyOtp`), login therefore fails with `403` `ACCOUNT_DISABLED` (`code = ACCOUNT_DISABLED` via `BaseException.codeFromType`), distinct from wrong-password `401`.

## CSRF bootstrap flow (`GET /api/auth/csrf`)

1. Client calls `GET /api/auth/csrf` (public, GET safe method — no CSRF header required).
2. `CookieCsrfTokenRepository` loads existing `XSRF-TOKEN` cookie token or generates a new one; because `CookieCsrfTokenRepository` saves deferred/new tokens during filter resolution, an `XSRF-TOKEN` cookie is set on the response when needed. Cookie is **not `HttpOnly`** (`withHttpOnlyFalse()`) so browser JS can read it.
3. `AuthController.csrf(CsrfToken)` returns `200 OK` `{"token": "<csrfToken.getToken()>"}`.
4. SPA sends `X-XSRF-TOKEN: <token from cookie>` (and cookies via `credentials: include`) on subsequent `POST`/`PATCH`/`PUT`/`DELETE` requests, including `/api/auth/refresh`, `/api/auth/logout`, `/api/auth/signup` (exempt so optional), wallet challenge/verify, KYC endpoints, admin endpoints, and `/api/admin/kyc/files/{id}/download-url` (POST).
5. CORS allowed origins come from `CorsProperties` (`@ConfigurationProperties(prefix = "app.cors")`, `List<String> allowedOrigins`; `CorsProperties` compact constructor falls back to the 3 HTTPS origins if null/empty). Base `application.yml` sets `app.cors.allowed-origins: ${CORS_ALLOWED_ORIGINS:https://www.nhx.finance,https://nhx.finance,https://admin.nhx.finance}` (so default and `prod` origins are only `https://www.nhx.finance`, `https://nhx.finance`, `https://admin.nhx.finance`). `application-dev.yml` overrides `app.cors.allowed-origins` with literal `http://localhost:3000,https://www.nhx.finance,https://nhx.finance,https://admin.nhx.finance` (adds localhost only in `dev`; `https://devnhx-finance.vercel.app` removed from defaults). Setting env `CORS_ALLOWED_ORIGINS` (comma-separated) binds to `app.cors.allowed-origins` via Spring relaxed binding and, as an OS environment variable in Spring Boot's property-source order, takes precedence over packaged YAML including `application-dev.yml`. `SecurityConfig` CORS config allows methods `GET, POST, PUT, DELETE, OPTIONS, PATCH`, allowed headers `*`, `allowCredentials=true`, `maxAge=3600`, and `exposedHeaders` `["X-Trace-Id"]` so cross-origin browser JS can read the response trace header.

## Refresh token rotation and replay detection

`POST /api/auth/refresh` requires `refreshToken` cookie (controller `extractCookieValue(request, jwtTokenProvider.getJwtRefreshCookieName())`; missing -> `401` `UNAUTHORIZED` `"Missing refresh token"`) and valid CSRF header. No request body is read.

`AuthService.refreshToken(rawToken)` runs rotation in `transactionTemplate.execute(status -> rotateLocked(rawToken))` and throws any resulting failure exception **outside** the `transactionTemplate` callback — so replay revocations written inside `rotateLocked` commit even though HTTP returns 401.

```mermaid
sequenceDiagram
    autonumber
    participant C as Client
    participant AC as AuthController
    participant AS as AuthService
    participant DB as PostgreSQL (RefreshToken row locked)

    C->>AC: POST /api/auth/refresh (Cookie: refreshToken=..., XSRF-TOKEN cookie + X-XSRF-TOKEN header)
    AC->>AC: Extract refreshToken cookie (missing -> 401)
    AC->>AS: refreshToken(rawToken)
    AS->>AS: transactionTemplate.execute -> rotateLocked(rawToken)
    AS->>DB: SHA-256 hex hash of rawToken; findByTokenHash with PESSIMISTIC_WRITE lock
    alt Hash not found
        AS->>DB: return RotationOutcome failure (nothing to revoke); TX commits
        AS-->>AC: outside TX throw UnauthorizedException -> 401
    else Existing token is used or revoked (replay / reuse)
        AS->>DB: mark family revoked: refreshTokenRepository.revokeFamily(familyId, now) UPDATE revoked_at on all unrevoked family rows
        AS->>DB: return RotationOutcome failure; TX COMMITS family revocation
        AS-->>AC: outside TX throw UnauthorizedException ("Refresh token reuse detected; session revoked") -> 401
    else Token expired
        AS->>DB: set revokedAt=now on that row; return failure; TX commits
        AS-->>AC: outside TX throw 401 ("Refresh token expired. Please login again")
    else User disabled
        AS->>DB: revokeAllByUserId(userId, now); return disabled outcome; TX commits
        AS-->>AC: outside TX throw AccountDisabledException -> 403 ACCOUNT_DISABLED
    else Valid unused unexpired token for enabled user
        AS->>DB: Generate newRefreshRaw; existing.usedAt=now, existing.revokedAt=now, existing.replacedByHash=newHash (row retained for replay detection)
        AS->>DB: Insert replacement RefreshToken with same family_id, new token hash, expiry_date = now + refreshTokenExpiry
        AS->>AS: Generate new access JWT with user.id and current user.tokenVersion
        AS->>DB: return success RotationOutcome -> TX commits rotation
        AS-->>AC: AuthResponse
        AC-->>C: HTTP 200 Set-Cookie rotated accessToken + refreshToken, AuthSessionResponse JSON
    end
```

Why keeping used rows matters: deleting a refresh token on rotation would erase the evidence needed to distinguish a benign unknown string from a stolen old token being replayed. Retaining `used_at`/`revoked_at` rows lets `isRevokedOrUsed()` detect reuse and revoke the entire `family_id`.

## Logout

`POST /api/auth/logout` (URL `permitAll`, **CSRF required**):

- Controller reads `refreshToken` cookie and access token (`Authorization: Bearer` header first, else `accessToken` cookie). If either is non-blank it calls `AuthService.logout(refreshToken, accessToken)`. Missing tokens are tolerated and still return `200` with cleared cookies.
- Refresh handling: hashes cookie value with SHA-256; if a row exists, runs `transactionTemplate` update setting `revokedAt = now` and `revokeFamily(familyId, now)` (revokes all unrevoked tokens in that family). Exceptions during refresh revocation are caught and logged at `warn` by exception class simple name so logout cookie clearing still proceeds.
- Access denylist: parses access JWT with `tokenProvider.parseAccessToken` (must be valid signature/type/expiry); if `jti` is non-blank and not already in `revoked_access_tokens`, saves `RevokedAccessToken(jti, expiresAt = claim expiration, createdAt = now)`. Invalid JWT or duplicate insert is logged at `debug` and ignored.
- Response: `200 OK` with two `Set-Cookie` clean headers (`accessToken=""` Path `/`, `refreshToken=""` Path `/api/auth`, both `Max-Age=0`, `HttpOnly`, configured `Secure`/`SameSite`) and body `{"message":"Logged out successfully"}`.
- `RevokedAccessTokenCleaner` (`@Scheduled(fixedDelayString = "${app.auth.cleanup-interval-ms:3600000}")`, enabled unless `app.auth.cleanup-enabled=false`) deletes expired `revoked_access_tokens` rows hourly so the table stays bounded by live denylisted JWT lifetimes.

## Forgot password, resend OTP, and reset password

### Anti-enumeration design

Both public email-initiating endpoints return a fixed HTTP `200` body regardless of whether the account exists:

| Endpoint | Request | Fixed `200` response message | When OTP is enqueued | Silent vs surfaced throttling |
|---|---|---|---|---|
| `POST /api/auth/forgot-password` | `ForgotPasswordRequest{email}` | `"If the email exists, a password reset code has been sent"` | Only if `userRepository.findByEmail(normalizedEmail)` is present and `user.isEnabled()`. Sends `OtpPurpose.PASSWORD_RESET` via outbox `PASSWORD_RESET_OTP`. | `RateLimitService.checkPublicEmailFlowAllowed(clientIp)` runs first and throws `429` once >30 requests from the same IP in 15m (IP-based, independent of account existence — no oracle). Inside lookup, `TooManyRequestsException` from per-email 60s cooldown or 5/hour cap is caught and suppressed (logged debug), and any other `RuntimeException` during enqueue is caught and logged (`warn` class name only) so HTTP 200 is still returned. |
| `POST /api/auth/resend-otp` | `ResendOtpRequest{email}` | `"If the email exists, a verification code has been sent"` | Only if user exists and `!user.isEmailVerified()`. Sends `OtpPurpose.EMAIL_VERIFICATION` via `OTP_EMAIL`. | Same per-IP `429` (>30/15m) and silent per-email cooldown/hourly suppression. Already-verified accounts silently return 200 with no new email. |

Because OTP emails are delivered asynchronously by `NotificationOutboxRelay` after transaction commit, an SMTP outage never turns a real account's forgot-password request into a 5xx while unknown emails return 200 — eliminating the classic SMTP-error enumeration oracle. SMTP failures only affect outbox row status (`PENDING` retry or `DEAD`), never the HTTP response.

### Password reset (`POST /api/auth/reset-password`)

1. `ResetPasswordRequest` validation: `email` `@NotBlank @Email`, `otp` `@NotBlank @Pattern(regexp="\\d{6}")` (strictly six digits), `newPassword` `@NotBlank @Size(min=8)`. Validation failure -> `400` `VALIDATION_FAILED` with `errors[]` (no rejected values).
2. `AuthService.resetPassword` (`@Transactional`):
   - Normalizes email (lowercase, trim) and calls `otpService.consumeOtp(email, OtpPurpose.PASSWORD_RESET, request.otp())` (`REQUIRES_NEW` — wrong OTP increments attempt count and throws `401`; the outer password update rolls back, the OTP attempt increment commits).
   - Loads user (else `404` `RESOURCE_NOT_FOUND`), sets `passwordHash = passwordEncoder.encode(newPassword)` (BCrypt), increments `user.tokenVersion` by 1, saves user.
   - Calls `refreshTokenRepository.revokeAllByUserId(user.getId(), now)` setting `revoked_at = now` on all unreclaimed refresh tokens across all families/devices for that user.
   - Calls `otpService.invalidateAllUnusedOtps(email)` marking unused OTPs of **both** purposes used.
3. Controller returns `200 OK` with clean `accessToken` and `refreshToken` cookies (`Max-Age=0`, matching original paths) and `{"message":"Password reset successfully"}`.
4. Existing access JWTs become invalid on their next request because `JwtAuthenticationFilter` compares JWT `ver` against the bumped `users.token_version`.

## Admin enable / disable endpoint

`AdminUserController` (`/api/admin/users`) protected by URL rule `/api/admin/users/**` `hasRole("ADMIN")` (before broad `/api/admin/**`) and method `@PreAuthorize("hasRole('ADMIN')")`:

`PATCH /api/admin/users/{userId}/enabled` (CSRF required) with JSON `AdminUserEnabledRequest{enabled: Boolean @NotNull}`:

- Calls `AuthService.setUserEnabled(userId, enabled)` (`@Transactional`):
  - Loads user by ID (`404` `RESOURCE_NOT_FOUND` if missing).
  - Sets `user.enabled = enabled` and always increments `user.tokenVersion` by 1 (both enable and disable invalidate prior JWT access tokens via `ver`).
  - When `enabled == false`, also calls `refreshTokenRepository.revokeAllByUserId(userId, now)` revoking all active refresh tokens so the user cannot refresh their way back in while disabled.
  - When `enabled == true`, does not restore previously revoked refresh tokens — existing access JWTs remain invalid (`ver` mismatch), so user authenticates again via `/login`.
- Returns `200 OK` `AdminUserEnabledResponse` `{userId, enabled}`.
- While disabled: `login` fails `403` `ACCOUNT_DISABLED` (`DisabledException`), `refresh` fails `403` `ACCOUNT_DISABLED` and revokes user refresh tokens, `JwtAuthenticationFilter` rejects access tokens (`userDetails.isEnabled()` false -> unauthenticated -> `401` on protected routes), `KycService.initiateKyc`/`submitDocuments` reject disabled accounts with `403` `ACCOUNT_DISABLED`, and wallet challenge creation rejects disabled users with `403` `ACCOUNT_DISABLED`. (KYC `/api/kyc/status` and file-owner checks do not add separate `enabled` checks beyond JWT authentication.)

## Token invalidation summary

| Action | Refresh tokens | Access tokens | Other state |
|---|---|---|---|
| `POST /api/auth/verify-otp` | Issues new family | Issues new JWT with current `ver` | Sets `enabled=true`, `email_verified=true` |
| `POST /api/auth/login` | Issues new family (old families remain until expiry/revocation) | Issues new JWT | Sets `last_login_at` |
| `POST /api/auth/refresh` | Rotates single row in same family; replay revokes whole family | Issues new JWT with current `ver` | Used row retained with `used_at`/`replaced_by_hash` |
| `POST /api/auth/logout` | Revokes the presented refresh token's family | Denylists presented access JWT `jti` in `revoked_access_tokens` | Clears cookies on response |
| `POST /api/auth/reset-password` | Revokes all refresh tokens for user | Bumps `token_version` (`ver` mismatch for old JWTs) | Replaces BCrypt hash, invalidates all unused OTPs, clears cookies |
| `PATCH /api/admin/users/{userId}/enabled` | Revokes all refresh tokens only when `enabled=false` | Bumps `token_version` on both enable and disable | Toggles `enabled`; disabled users rejected on each request |
| `AuthService.logoutAllDevices(userId)` (service method — no controller endpoint currently calls it) | Revokes all refresh tokens for user | Bumps `token_version` | Exists for service callers only |
