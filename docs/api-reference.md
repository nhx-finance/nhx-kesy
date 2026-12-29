# NHX KESY API reference

Detailed endpoint contracts, cookie/CSRF rules, payment and SDK confirmation semantics, and error schema. [Back to README](../README.md) · [Configuration and deployment](configuration-and-deployment.md)

## Endpoint reference

### Conventions

- All endpoints return JSON except KYC file streaming endpoints (`application/pdf`, `image/jpeg`, `image/png`, or `application/octet-stream`) and actuator/Prometheus text endpoints.
- Errors use `application/problem+json` (see [Error contract and trace IDs](#error-contract-and-trace-ids)).
- Role names below are `@PreAuthorize` roles (each maps to authority `ROLE_<NAME>`). Every authenticated request also passes `JwtAuthenticationFilter`, which loads the current user row from PostgreSQL and rejects disabled users, mismatched `token_version` (`ver` claim), and denylisted `jti` values.
- Pagination endpoints return a Spring `Page` serialized in `VIA_DTO` mode (`EnableSpringDataWebSupport.PageSerializationMode.VIA_DTO` in `NhxkesyApplication`): top-level `content` array plus `page` metadata (`size`, `number`, `totalElements`, `totalPages`). Page parameters are validated (`@Min(0)` `page`, `@Min(1) @Max(100)` `size`).

### Authentication endpoints

Base path `/api/auth` (`AuthController`). Session responses return `AuthSessionResponse`:

```json
{
  "userId": "3f6c1d2e-9a4b-4c8d-8e1f-0123456789ab",
  "expiresIn": 900,
  "role": "INSTITUTIONAL_USER",
  "tokenType": "Cookie"
}
```

`expiresIn` is access-token lifetime in **seconds**. `accessToken` and `refreshToken` are only in `Set-Cookie` headers (`HttpOnly`), never in JSON.

| Method and path | Auth / CSRF | Request body or input | Success | Response body and notable errors |
|---|---|---|---|---|
| `POST /api/auth/signup` | Public (`permitAll`), CSRF exempt | JSON `SignupRequest`: `email` string (`@NotBlank @Email`, normalized lowercase trim), `password` string (`@NotBlank`, min 8 chars) | `201 Created` | `{"message":"OTP sent to email"}`. User created with `role=INSTITUTIONAL_USER`, `enabled=false`, `emailVerified=false`; `EMAIL_VERIFICATION` OTP and `OTP_EMAIL` outbox row written in same transaction. Errors: `400` validation, `409` `CONFLICT` (email already registered; race also protected by `uk_users_email`), `429` `TOO_MANY_REQUESTS` from per-email OTP limits when signup transaction fails on cooldown/hourly cap. |
| `POST /api/auth/verify-otp` | Public, CSRF exempt | JSON `VerifyOtpRequest`: `email` (`@NotBlank @Email`), `otp` string (`@NotBlank @Size(min=6,max=6)`; length-only bean rule, hash check decides validity) | `200 OK` + `accessToken` and `refreshToken` cookies | `AuthSessionResponse`. Consumes **only** `OtpPurpose.EMAIL_VERIFICATION` (a password-reset OTP never logs a user in). Sets `emailVerified=true`, `enabled=true`, `verifiedAt`, enqueues `WELCOME_EMAIL` (dedupe `welcome:{userId}`). Errors: `401` invalid/expired/exhausted OTP (attempt increment commits in `REQUIRES_NEW` even though outer method rolls back), `409` `CONFLICT` if email already verified (never re-enables or re-verifies an account), `404` user missing. |
| `POST /api/auth/login` | Public, CSRF exempt | JSON `LoginRequest`: `email` (`@NotBlank @Email`), `password` (`@NotBlank`) | `200 OK` + session cookies | `AuthSessionResponse`. Uses `AuthenticationManager` (`DaoAuthenticationProvider` + BCrypt). Errors: `401` bad credentials (records failure), `403` `ACCOUNT_DISABLED` when `DisabledException` is raised (`enabled=false`, including users who have not yet completed OTP verification) or user disabled after auth, `403` `EMAIL_NOT_VERIFIED` if enabled without verified email, `429` `TOO_MANY_REQUESTS` on rate limit. |
| `POST /api/auth/refresh` | `permitAll` URL rule; **CSRF required** | No body. Reads `refreshToken` cookie (name configurable via `jwt.refresh-cookie-name`, default `refreshToken`); cookie has `Path=/api/auth` so browser sends it automatically to this path | `200 OK` + rotated `accessToken` and `refreshToken` cookies | `AuthSessionResponse`. Requires `X-XSRF-TOKEN` header (`403` `CSRF_TOKEN_INVALID` otherwise). Missing/unknown/expired token -> `401` `UNAUTHORIZED`; replay of an already used or revoked token revokes the entire refresh family inside the committing rotation transaction before returning `401`; disabled account -> `403` `ACCOUNT_DISABLED` and user refresh tokens revoked. |
| `POST /api/auth/logout` | `permitAll` URL rule; **CSRF required** | No body. Optional `refreshToken` cookie and/or access token from `Authorization: Bearer` header (preferred) or `accessToken` cookie | `200 OK` + both cookies cleared (`Max-Age=0`, matching paths) | `{"message":"Logged out successfully"}`. Works even with no tokens. Revokes the matching refresh token's whole `family_id` (`revoked_at`) and persists the access token's `jti` to `revoked_access_tokens` until JWT expiry. Errors: `403` CSRF. |
| `POST /api/auth/forgot-password` | Public, CSRF exempt | JSON `ForgotPasswordRequest`: `email` (`@NotBlank @Email`) | `200 OK` | Always generic `{"message":"If the email exists, a password reset code has been sent"}` for known and unknown emails. Only enabled users get a `PASSWORD_RESET` OTP. Per-email 60s cooldown and 5/hour cap are **silently suppressed** (logged at debug, still returns 200); per-IP limit (30 requests per 15 minutes in `RateLimitService`) returns `429` `TOO_MANY_REQUESTS`. SMTP outages cannot change the response because emails go through outbox. |
| `POST /api/auth/reset-password` | Public, CSRF exempt | JSON `ResetPasswordRequest`: `email` (`@NotBlank @Email`), `otp` (`@Pattern("\\d{6}")` 6 digits), `newPassword` (`@NotBlank`, min 8) | `200 OK` + cookies cleared | `{"message":"Password reset successfully"}`. Verifies `OtpPurpose.PASSWORD_RESET`, encodes BCrypt password hash, increments `users.token_version` (invalidates access JWTs with old `ver`), revokes all user refresh tokens, invalidates all unused OTPs for the email. Errors: `400` format (`VALIDATION_FAILED`), `401` invalid/expired OTP. |
| `POST /api/auth/resend-otp` | Public, CSRF exempt | JSON `ResendOtpRequest`: `email` (`@NotBlank @Email`) | `200 OK` | Generic `{"message":"If the email exists, a verification code has been sent"}`. Sends `EMAIL_VERIFICATION` only when account exists and `!emailVerified`. Silent per-email cooldown/hourly suppression; per-IP limit (30/15m) -> `429`. |
| `GET /api/auth/csrf` | `permitAll` | None | `200 OK` (sets `XSRF-TOKEN` cookie when no valid cookie token is already present) | `{"token":"<csrf token>"}`. Browser SPA calls this first, reads the non-`HttpOnly` `XSRF-TOKEN` cookie, and echoes it as `X-XSRF-TOKEN` header. |

`OtpService` rules (apply to both purposes):

- Codes are 6-digit OTPs (`OtpGenerator`), stored only as `otp_code` = HMAC-SHA256 hex of `email:purpose:code` keyed by `app.otp.hash-pepper` (never plaintext).
- Default TTL `app.otp.expiry = 10m`, `max_attempts = 5`, `resend-cooldown = 60s`, `max-per-hour = 5`. New code issuance marks prior unused codes for that `(email, purpose)` as used; DB partial unique index `uk_otps_active_purpose` enforces at most one unused row per `(email, purpose)`.
- Consumption locks the latest unused row (`OtpRepository` pessimistic lock), increments `attempt_count`, and commits via `PROPAGATION_REQUIRES_NEW` before throwing `401` on mismatch, expiry, or attempt exhaustion — parallel use of one OTP succeeds at most once and brute-force attempts persist across request failures.

### Cookie and CSRF contract

1. **Bootstrap:** call `GET /api/auth/csrf` with `credentials: include` (browser `fetch`) or your cookie jar. `SecurityConfig` uses `CookieCsrfTokenRepository.withHttpOnlyFalse()` with header name `X-XSRF-TOKEN` and `CsrfTokenRequestAttributeHandler`.
2. **Mutations:** on every non-safe HTTP method (`POST`, `PUT`, `PATCH`, `DELETE`), send `X-XSRF-TOKEN` equal to the `XSRF-TOKEN` cookie value and include cookies (`credentials: "include"`). CSRF is ignored **only** for these eight matchers in `SecurityConfig`:
   - `/api/auth/signup`
   - `/api/auth/login`
   - `/api/auth/verify-otp`
   - `/api/auth/forgot-password`
   - `/api/auth/reset-password`
   - `/api/auth/resend-otp`
   - `/api/newsletter/subscribe`
   - `/api/webhooks/payments/**`
3. **`/api/auth/refresh` and `/api/auth/logout` are NOT CSRF-exempt.** They are `permitAll` at URL-authorization level (so an expired access cookie does not block them), but CSRF still applies, and `refresh` still requires a valid `refreshToken` cookie.
4. **Access token lookup:** `JwtAuthenticationFilter` checks `Authorization: Bearer <jwt>` first; only if absent does it read the `accessToken` cookie. Bearer therefore takes precedence if both are supplied. The filter parses the JWT once via `JwtTokenProvider.parseAccessToken` (HS256 signature + `token_type=access` + expiry), loads `UserPrincipal` via `CustomUserDetailsService.loadUserById`, and checks `isEnabled()`, `ver` claim == `users.token_version`, and `jti` not in `revoked_access_tokens`. `AuthenticationManager` is **not** used in the filter — it is only used by `AuthService.login`.
5. **Filter rejections vs entry point:** when a JWT fails validation, `JwtAuthenticationFilter` clears the `SecurityContext` and continues the filter chain unauthenticated. Protected endpoints then fail URL/method authorization and the security `authenticationEntryPoint` writes `401 application/problem+json` (`code: UNAUTHORIZED`) via `ProblemDetailWriter`. Public `permitAll` endpoints still run (without authentication). CSRF failures are handled by the filter-chain `accessDeniedHandler` and return `403` with `code: CSRF_TOKEN_INVALID`.
6. **Cookie flags and paths:** `accessToken` (`Path=/`) and `refreshToken` (`Path=/api/auth`) are `HttpOnly` with `SameSite=Lax` by default. `Secure` is `false` for local `dev` (`COOKIE_SECURE` default `false`) and hardcoded `true` in `prod`. Cookie `Max-Age` and JWT `exp` derive from the same `Duration` properties.
7. **CORS:** `SecurityConfig.corsConfigurationSource()` binds origins from `CorsProperties` (`app.cors.allowed-origins`, overridable via comma-separated `CORS_ALLOWED_ORIGINS`). Defaults in `application.yml` (and inherited in `prod`) are **only** `https://www.nhx.finance`, `https://nhx.finance`, `https://admin.nhx.finance`; `application-dev.yml` overrides with `http://localhost:3000,https://www.nhx.finance,https://nhx.finance,https://admin.nhx.finance` (so localhost works only in `dev`). `https://devnhx-finance.vercel.app` is removed from defaults. Allowed methods remain `GET, POST, PUT, DELETE, OPTIONS, PATCH`, allowed headers `*`, `allowCredentials=true`, `maxAge=3600`, and `exposedHeaders` is explicitly `["X-Trace-Id"]` so browser JS can read the response trace header cross-origin. Adding other local frontend origins requires changing config (or setting `CORS_ALLOWED_ORIGINS`).
8. **Token invalidation summary:**
   - `users.token_version` (`ver` JWT claim) increments on password reset, `AuthService.logoutAllDevices` (service method; no public endpoint currently exposes it), and admin enable/disable. Password reset and admin disable also revoke refresh tokens; admin **enable** increments `token_version` too but does not un-revoke refresh tokens.
   - Single-session `POST /api/auth/logout` denylist persists access `jti` in `revoked_access_tokens` until its `expires_at`, and `RevokedAccessTokenCleaner` purges expired entries hourly (`app.auth.cleanup-interval-ms`).
   - Per-request checks (`enabled`, `token_version`, `jti`) mean revocation takes effect on the next authenticated request rather than waiting for the 15-minute access JWT to expire.

### User profile endpoints

Base path `/api/user` (`UserController`); all four methods have `@PreAuthorize("isAuthenticated()")` and require CSRF on `POST`.

| Method and path | Request body fields and validation | Success status and response | Notable errors |
|---|---|---|---|
| `POST /api/user/details` | `DetailsRequest`: `firstName` string (`@NotBlank`), `lastName` string (`@NotBlank`), `dob` ISO date `LocalDate` (`@NotNull @Past`), `country` (`@NotBlank`), `province` (`@NotBlank`), `timezone` (`@NotBlank`), `termsAgreed` boolean (`@NotNull`). **This method does not run the 18+ age check and does not set `terms_version`** — it stores `termsAgreed` directly into `users.terms_accepted`. | `200 OK` `{"message":"Details saved"}` | `400` `VALIDATION_FAILED`, `401`, `404` user not found |
| `POST /api/user` (root) | `UserProfileRequest`: `firstName` (`@NotBlank`), `lastName` (`@NotBlank`), `dateOfBirth` `LocalDate` (`@NotNull @Past`), `country` (`@NotBlank`), `province` (`@NotBlank`), `timezone` (`@NotBlank`), `termsAgreed` boolean (`@NotNull`), `termsVersion` string (`@NotBlank`). `UserService.saveProfile` additionally runs `validateAge` requiring **at least 18 years old** (`400` `VALIDATION_FAILED` otherwise). `termsAgreed=false` is accepted and stored as `false`, which makes `profileComplete` false. | `200 OK` `{"message":"Profile details saved successfully","profileComplete":true}` (note: runtime body is this `Map`, not `UserProfileResponse` despite the Swagger annotation). `profileComplete` is true only when all profile fields, `termsVersion`, and `termsAccepted=true` are present. | `400` `VALIDATION_FAILED` (including under-18 DOB), `401`, `404` |
| `GET /api/user` (root) | None | `200 OK` `UserProfileResponse`: `userId`, `email`, `firstName`, `lastName`, `dateOfBirth` (`yyyy-MM-dd`), `country`, `province`, `timezone`, `termsAgreed`, `termsVersion`, `profileComplete`, `kycStatus` | `401`, `404` |
| `GET /api/user/mints` | None | `200 OK` JSON array of `MintResponseDto` (up to latest 100 by `createdAt` desc): `id`, `amountKes`, `status` (`MintStatus`), `dateInitiated` (`yyyy-MM-dd` from mints `date_initiated` column), `treasuryTransactionId` (legacy DB column; `null` on new requests — never fabricated), `createdAt` (`Instant`), `walletAddress` | `401`, `404` user not found |

### Wallet endpoints

Base path `/api/wallet` (`WalletController`). All three endpoints require authentication (`@PreAuthorize("isAuthenticated()")`); `POST` calls require CSRF.

| Method and path | Request | Success | Response fields and errors |
|---|---|---|---|
| `POST /api/wallet/challenge` | JSON `WalletRequest`: `walletAddress` string (`@NotBlank @Size(max=64)`), `network` string (`@NotBlank @Size(max=40)`) | `201 Created` | `WalletChallengeResponse`: `{challengeId (UUID), walletAddress, network, message, expiresAt (Instant)}`. Requires account enabled (`403` `ACCOUNT_DISABLED` otherwise) and `user.kycStatus == VERIFIED` (`403` `KYC_NOT_VERIFIED` otherwise). Other errors: `400` invalid address/network (`BAD_REQUEST`), `401` unauthenticated, `409` `WALLET_ALREADY_WHITELISTED` if `(walletAddress, network)` belongs to another user, `429` `TOO_MANY_REQUESTS` over hourly challenge limit (`app.wallet.max-challenges-per-hour`, default 10). |
| `POST /api/wallet/verify` | JSON `VerifyWalletRequest`: `challengeId` (`UUID`, `@NotNull`), `signature` string (`@NotBlank @Size(max=512)`), `publicKey` string (`@NotBlank @Size(max=256)`) | `200 OK` | `WalletVerificationResponse`: `{walletId, walletAddress, network, status: "ACTIVE", verifiedAt, verified: true}`. Errors: `400` `BAD_REQUEST` (invalid public key/signature encoding or expired challenge), `403` `FORBIDDEN` (invalid signature or challenge owned by another user), `403` `ACCOUNT_DISABLED` or `KYC_NOT_VERIFIED` (user disabled or KYC no longer `VERIFIED` — checked before mirror call and re-checked in activation TX), `403` `WALLET_MISMATCH` (key curve/bytes do not control on-chain account, wrong network vs mirror network, mirror response `account` mismatch, unsupported multi-key structure, mirror 404 account), `404` `RESOURCE_NOT_FOUND` challenge/user not found, `409` `CONFLICT` challenge already consumed (or concurrent verify lost race) or `WALLET_ALREADY_WHITELISTED` wallet bound to another user, `429` `TOO_MANY_REQUESTS` after 10 failed signature attempts, `503` `SERVICE_UNAVAILABLE` mirror node unavailable/5xx/429 (ownership not verified and wallet not activated). |
| `GET /api/wallet/list` | None | `200 OK` | `WalletListResponse`: `{"wallets":[{"walletId","address","network","status","verified"}]}` where `address` is `wallets.wallet_address`, `status` is `WalletStatus` (`PENDING_VERIFICATION`, `ACTIVE`, `REVOKED`), `verified` is `status == ACTIVE && verified_at != null`. Returns **all** wallets linked to the user (including `PENDING_VERIFICATION` and `REVOKED`), not only verified ones. Errors: `401`, `404`. |

**Address and network normalization (`WalletAddressNormalizer`):**

- Accepted `network` values (trimmed, case-insensitive): `mainnet` or `hedera-mainnet` -> canonical `hedera-mainnet`; `testnet` or `hedera-testnet` -> canonical `hedera-testnet`. Anything else -> `400`.
- `walletAddress` must match `^[0-9]+\.[0-9]+\.[0-9]+$` (`shard.realm.num`, e.g. `0.0.12345`) and be at most 64 chars, with `shard >= 0`, `realm >= 0`, and `num > 0`, validated through Hedera `AccountId.fromString`. EVM `0x...` aliases and Hedera checksum suffixes (`0.0.12345-abcde`) are **rejected**.

**Canonical message signed by the wallet** (exact newline-joined UTF-8 string stored in `wallet_challenges.message` — sign these exact bytes, no reformatting):

```text
NHX KESY Wallet Ownership Verification
Domain: <app.domain, default localhost in dev>
Network: <hedera-mainnet or hedera-testnet>
Wallet: <normalized shard.realm.num>
User: <user UUID>
Nonce: <base64url 24-byte random nonce, no padding>
Issued-At: <UTC ISO-8601 Instant truncated to seconds>
Expires-At: <UTC ISO-8601 Instant truncated to seconds>
I confirm I control this Hedera account and authorize it as my KESY payout wallet.
```

**Signature and Mirror Node verification rules:**

- `publicKey` is parsed with Hedera SDK `PublicKey.fromString(trimmed)` and must be `ED25519` or `ECDSA` secp256k1 (stored on success as `public_key` DER string `toStringDER()` and `key_type` `ED25519`/`ECDSA`).
- `signature` decoding (`WalletSignatureCodec.decode`) accepts hex (optional `0x` prefix), standard Base64, or URL-safe Base64. For ECDSA, 64-byte raw `r||s` is accepted directly and DER signatures are normalized to 64-byte raw form.
- `WalletVerificationService` verifies the exact stored message bytes via Hedera `PublicKey.verify(messageBytes, signatureBytes)`: ED25519 verifies the raw message bytes; ECDSA secp256k1 (`PublicKeyECDSA.verify`) hashes the message with **Keccak-256** (`calcKeccak256(message)`) before ECDSA verification. Do not pre-hash with SHA-256 or use EVM personal_sign prefixes. Invalid signature increments the failed-attempt counter and returns `403` `FORBIDDEN`.
- Mirror network configuration (`HederaMirrorNodeAccountVerifier.resolveMirrorNetwork`): `app.wallet.mirror-network` (`WalletProperties.mirrorNetwork()`), when non-blank, is normalized with `WalletAddressNormalizer.normalizeNetwork`; only if blank does it fall back to inferring from `testnet`/`mainnet` in `mirror-node-url`. If neither resolves (custom proxy URL with blank `mirror-network`), constructor throws `IllegalArgumentException` and **fails startup**. YAML sets explicit `mirror-network` defaults (`hedera-testnet` in `application.yml` and `application-test.yml`, `hedera-mainnet` in prod via `HEDERA_MIRROR_NETWORK`). In `verifyAccountKey`, `mirrorNetwork != null` always requires `network.equals(mirrorNetwork)` else `WalletMismatchException` (`403` `WALLET_MISMATCH`).
- Mirror HTTP GET `/api/v1/accounts/{walletAddress}` checks:
  - Account 404 -> `WalletMismatchException` (`403` `WALLET_MISMATCH`); mirror 5xx/429/unreachable -> `ServiceUnavailableException` (`503`, static problem detail).
  - If the response JSON contains `"account"` as a **non-blank string**, it is normalized with `WalletAddressNormalizer.normalizeAddress` and must equal the requested canonical `walletAddress` — mismatch (or unparseable account ID) throws `WalletMismatchException` (`403` `WALLET_MISMATCH`). (Non-string or blank `"account"` values are skipped by that cross-check.)
  - `key` field is decoded (Hedera protobuf `Key`, raw 32-byte ED25519 / 33-byte ECDSA, or DER string), `_type` when present must be `ED25519` or `ECDSA` matching parsed key bytes (non-single-key structures rejected), curve must match signing key, and raw public key bytes must equal the signing public key (`MessageDigest.isEqual`), else `WalletMismatchException`.

**Two-phase transaction boundary (`WalletVerificationService.verifyChallenge`):**

`verifyChallenge` is **not `@Transactional`** — Mirror Node HTTP never runs inside a DB transaction or while holding a row lock:

1. **Outside transaction:**
   - Load challenge by `challengeId` (`findById`, `404` if missing) and `validateChallengeState(userId, initial, now)`: owner must equal caller (`403` `FORBIDDEN`), `consumedAt == null` (`409` `CONFLICT` if already used), `expiresAt.isAfter(now)` (`400` `BAD_REQUEST` if expired).
   - Load `User` (`404` if missing) and `checkUserEligible` (`enabled` else `403` `ACCOUNT_DISABLED`; `kycStatus == VERIFIED` else `403` `KYC_NOT_VERIFIED`).
   - Check per-challenge failed-signature Caffeine counter `< 10` (`429` `TOO_MANY_REQUESTS` when `>= 10`).
   - Parse key and signature and run Hedera `PublicKey.verify` over `initial.message` UTF-8 bytes (increments counter and throws `403` on failure). Caffeine cache entry TTL is `2 * challengeTtl` (10m default).
   - Call `onChainAccountVerifier.verifyAccountKey(initial.network, initial.walletAddress, publicKey)` over HTTP **outside any DB transaction or lock**.
2. **Short `TransactionTemplate` atomic activation block (`completeActivation`)** — runs only after mirror verification returns without error:
   - Locks the challenge row with `findByIdForUpdate` (`PESSIMISTIC_WRITE`, `404` if now missing) and re-runs `validateChallengeState` (owner, still unconsumed, still unexpired — concurrent winner or expiry here yields `409`/`400`).
   - Re-loads `User` and re-runs `checkUserEligible` (`enabled` and KYC `VERIFIED`) — a user disabled or de-verified during the mirror call cannot activate.
   - Looks up or constructs `Wallet` by `(walletAddress, network)`; rejects binding to another user (`409` `WALLET_ALREADY_WHITELISTED`).
   - Sets `publicKey` (DER), `keyType`, `status = ACTIVE`, `verifiedAt = now`, saves wallet, sets `challenge.consumedAt = now` and saves challenge — all committed together by the `TransactionTemplate`.
   - After the template returns non-null response, `failedAttempts` cache entry for the challenge is invalidated and the response returned.

**Concurrency consequence:** two concurrent `verify` calls with valid signatures can both pass phase 1 and perform the read-only Mirror Node GET concurrently, but only one acquires the activation lock and commits `consumedAt`; the other blocks on `PESSIMISTIC_WRITE` and then fails `validateChallengeState` with `409` `CONFLICT` (`Challenge already used`). `WalletConcurrencyIntegrationTest.concurrentVerifyOnSameChallengeAllowsExactlyOneWinner` verifies this on real PostgreSQL. Expired/single-use challenges default to `app.wallet.challenge-ttl` = `5m`.

`POST /api/wallet/add` is **removed** (no controller mapping; returns 404 for an authenticated caller). Wallets can only become `ACTIVE` through challenge + signature + Mirror Node verification. V4-backfilled legacy wallets are `PENDING_VERIFICATION` with null `verified_at` and are rejected by mint request, approval, and execution checks (`MintConventions.verifyWallet` checks ownership, `status == ACTIVE` and `isVerified()`, non-blank address, and network match with `app.mint.network`).

### User KYC endpoints

Base path `/api/kyc` (`KycController`), all methods `@PreAuthorize("isAuthenticated()")`.

| Method and path | Input | Success | Response and notable errors |
|---|---|---|---|
| `POST /api/kyc/initiate` | No body | `202 Accepted` | JSON map `{"kycId":"<KYC case UUID>","status":"INITIATED","message":"KYC initiated. Proceed with document submission."}` (for already-`SUBMITTED` case returns `status:"SUBMITTED"` and message `"KYC submission is already under review"` without downgrade). Locks user row; `VERIFIED` -> `409`, disabled account -> `403` `ACCOUNT_DISABLED`. Allowed from `UNVERIFIED`, `PENDING`, `REJECTED`, `RESUBMISSIONREQUIRED` (moves case and user projection to `INITIATED`, records `CASE_INITIATED` audit row; creates case if missing). Already `INITIATED` returns unchanged. `kycId` is always the **KYC case ID**, not a document/submission ID. |
| `POST /api/kyc/submit` (`consumes = multipart/form-data`) | Part `data` (required): JSON `KycSubmissionRequest`. Part `documentFront` (required multipart file). Part `documentBack` (optional in controller signature; required by validator except `PASSPORT`). `KycSubmissionRequest` fields: `fullName` string (`2..200` chars), `dob` ISO `LocalDate` (`@Past`, plus service 18+ age check), `documentType` string (`NATIONAL_ID`, `PASSPORT`, `DRIVERS_LICENSE`; aliases such as `id`, `national-id`, `drivers-licence` normalized by `KycDocumentValidator.normalizeDocumentType`), `documentNumber` string (`3..64` chars, regex `^[A-Za-z0-9 -]+$`) | `202 Accepted` | `KycSubmissionResponse`: `{"kycId":"<case UUID string>","submissionId":"<document attempt UUID string>","status":"SUBMITTED","message":"KYC documents submitted successfully. Your submission is under review."}`. Allowed from `UNVERIFIED` or `PENDING` (auto-creates/initiates case), `INITIATED`, `RESUBMISSIONREQUIRED`. Returns `409` from `SUBMITTED`, `VERIFIED`, and `REJECTED` (`REJECTED` must call `POST /initiate` first). Other errors: `400` validation/file rules, `401`, `403` account disabled, `413` container upload limit, `503` storage failure (client detail static generic). |
| `GET /api/kyc/status` | None | `200 OK` | `KycStatusResponse`: `status` (`KycStatus`), `documents` (list of side labels `"documentFront"` / `"documentBack"` for the current document — not file paths), `caseId` (string UUID or `null` if no case row), `version` (`Long` case version or `null`), `rejectionReason` (customer-safe `customer_message` only when case status is `REJECTED` or `RESUBMISSIONREQUIRED`, else `null`). |
| `GET /api/kyc/files/{documentId}/content?side=front` | Path `documentId` UUID; query `side` default `front` (case-insensitive `front` or `back`) | `200 OK` binary stream | Streams owning user's document (works for current or superseded own submissions). Non-owner, nonexistent document, or missing side file -> `404` (`RESOURCE_NOT_FOUND`); invalid `side` value -> `400`. Response headers: canonical `Content-Type`, `Content-Disposition: attachment; filename="kyc-document-front.<ext>"` (or `back`), `X-Content-Type-Options: nosniff`, `Cache-Control: no-store, private`. Owner download writes a `DOCUMENT_DOWNLOADED` audit event. |

`KycStatus` enum values (exact names, stored as strings): `UNVERIFIED`, `PENDING`, `INITIATED`, `SUBMITTED`, `VERIFIED`, `REJECTED`, `RESUBMISSIONREQUIRED` (legacy spelling — no underscore between `RESUBMISSION` and `REQUIRED`), and `SUPERSEDED`. `SUPERSEDED` is used on old `kyc_documents` attempt rows when replaced, not on `kyc_cases` or `users` projection.

**KYC document file rules (`KycDocumentValidator`):**

- Size must be `1` byte to `10 MiB` (`10,485,760` bytes), within container multipart `10MB` per-file and `25MB` request limits. Oversize at container level -> `413` `PAYLOAD_TOO_LARGE`; validator size failure -> `400` `INVALID_DOCUMENT`.
- Canonical MIME type (trimmed, lowercased by validator) must be exactly `image/jpeg`, `image/png`, or `application/pdf` and match filename extension (`.jpg`/`.jpeg` for `image/jpeg`, `.png` for `image/png`, `.pdf` for `application/pdf`).
- Magic bytes must match: PNG 8-byte signature; JPEG `FF D8 FF` start and `FF D9` end; PDF `%PDF-` found within first 1024 bytes and `%%EOF` within last 1024 bytes.
- Images are read with ImageIO (full `reader.read(0)` decode must succeed, rejecting truncated/corrupt images) and width/height must each be `50..12000` px with total pixels `<= 40,000,000` (`app.kyc.min-image-dimension`, `max-image-dimension`, `max-image-pixels`).
- Filename basename is extracted (both `/` and `\` treated as separators), control characters rejected, `..` and names > 255 chars rejected; storage keys use generated UUIDs, never client filenames.
- SHA-256 is computed for each file; front and back SHA-256 hashes must differ.
- **Malware scanning boundary and production guard (`KycScannerConfig`):** `MalwareScanner` is an integration interface invoked after byte/magic/dimension checks, but **built-in antivirus scanning is not implemented** in this codebase. When no other `MalwareScanner` bean is registered (`@ConditionalOnMissingBean`), `KycScannerConfig.passThroughMalwareScanner` checks `Environment.getActiveProfiles()`: in non-prod profiles (`dev`, `test`, etc.) it returns `PassThroughMalwareScanner`, which approves every file without AV scanning. When `prod` is among active profiles and `app.kyc.allow-unscanned` (`ALLOW_UNSCANNED_KYC`, default `false`) is `false`, the bean method **throws `IllegalStateException` and fails startup**. Startup with `prod` succeeds via pass-through only if an operator explicitly opts in by setting `app.kyc.allow-unscanned=true` (`ALLOW_UNSCANNED_KYC=true`) — a deliberate risk-acceptance override, not a malware guarantee. Production deployments should register a real `MalwareScanner` bean (for example a ClamAV or Microsoft Defender quarantine integration) so this fallback bean is never created. `KycScannerConfigTest` verifies both the prod failure/opt-in and non-prod fallback behavior.

**KYC failure mapping and durable orphan cleanup (`KycService`, `KycStorageCleanupService`):**

- Upload/storage failures (`storageService.store` throwing `StorageException` or other failure) are compensated for already attempted keys and propagate: `StorageException` maps to `503` (`STORAGE`, static 5xx detail). Validation failures happen **before** upload and return `400` (`VALIDATION_FAILED` or `INVALID_DOCUMENT`), container oversize returns `413` `PAYLOAD_TOO_LARGE`, and state conflicts return `409` `CONFLICT`.
- If `KycSubmissionPersistence.persistSubmission` throws after uploads (for example a uniqueness or FK violation or optimistic-lock failure), compensation runs first and then **the original `RuntimeException` is rethrown unchanged** (only a non-`RuntimeException` checked exception would be wrapped in `StorageException`). Consequently persistence errors map through `GlobalExceptionHandler` to their real statuses: `DataIntegrityViolationException` -> `409` (e.g. `DUPLICATE_RESOURCE`) or `400` (`23502` `MISSING_REQUIRED_FIELD`), `OptimisticLockingFailureException` -> `409` `CONCURRENT_MODIFICATION`, `BaseException` -> its own HTTP status/code, and unexpected `RuntimeException` -> `500` `INTERNAL_ERROR` with static safe detail — they are **no longer** disguised as a 503 storage failure.
- Durable orphan cleanup (V7 `kyc_storage_cleanup_tasks`): inside `compensateUploadedObjects`, each `storageService.delete(key)` failure adds the key to `failedDeletes`. If that list is non-empty, `KycService` calls `KycStorageCleanupService.recordFailedDeletes(failedDeletes, "COMPENSATION_DELETE_FAILED")`. `recordFailedDeletes` is `@Transactional` and runs **after** the failed `persistSubmission` transaction has already rolled back, so its rows commit independently in a fresh transaction. It truncates reason to 64 chars, checks `findByObjectKey` and relies on unique `uk_kyc_storage_cleanup_object_key` to dedupe by `object_key`, and inserts rows with `attempts = 0` and `next_attempt_at = now + 30s`. If recording cleanup tasks itself throws, `KycService` logs an error with stack trace server-side and still rethrows the original failure.
- Retry worker: `KycStorageCleanupScheduler` is a `@Component` conditional on `app.kyc.cleanup-enabled=true` (`havingValue="true", matchIfMissing=true`, default `true`, explicitly `false` in `application-test.yml`) scheduled at fixed delay `app.kyc.cleanup-interval` (default `60s`). It calls public `KycStorageCleanupService.processBatch()`:
  - Fetches up to 50 due tasks (`nextAttemptAt <= now`, ordered `nextAttemptAt` ascending) in a short `TransactionTemplate` read transaction, then closes it.
  - Calls `storageService.delete(objectKey)` **outside** a transaction for each task. On success, deletes the cleanup task row by ID in a short `TransactionTemplate` transaction and increments the completed count (`processBatch()` returns total completed count).
  - On failure, opens a short `TransactionTemplate` update setting `attempts = attempts + 1`, `nextAttemptAt = now + min(3600, 30 * 2^min(attempts, 7))` seconds (sequence 60, 120, 240, 480, 960, 1920, then 3600 cap), and `lastError = e.getClass().getSimpleName()` (sanitized exception class simple name only, column length 255). Rows are never marked permanently dead — failed tasks keep retrying until deleted or manually resolved.

### Admin KYC endpoints

Base path `/api/admin/kyc` (`AdminKycController`). URL-level `SecurityConfig` matcher `/api/admin/kyc/**` (listed before broad `/api/admin/**`) requires `hasAnyRole("ADMIN", "KYC_REVIEWER")`, and every method also has `@PreAuthorize("hasAnyRole('ADMIN','KYC_REVIEWER')")` — mint-only roles are denied with `403` at the security filter chain (and still guarded at method level). Mutating requests require CSRF.

| Method and path | Roles / parameters / body | Success and response | Notable errors |
|---|---|---|---|
| `GET /api/admin/kyc` | Roles `ADMIN`, `KYC_REVIEWER`. Params: `status` optional `KycStatus` (filters on **case** status while returning each case's current document), `page` default `0` (`@Min(0)`), `size` default `20` (`@Min(1) @Max(100)`). Sorted by document `submittedAt` desc. | `200 OK` `Page<KycCaseAdminResponse>` with records: `caseId` (UUID), `currentSubmissionId` (UUID), `userId` (UUID), `fullName`, `documentType`, `documentNumberMasked` (`"****"` plus last 4 chars, or `"****"` if length < 4), `status` (case `KycStatus`), `submissionStatus` (document `KycStatus`), `version`, `reviewerId`, `reviewedAt`, `submittedAt` (`Instant` from `TIMESTAMPTZ` `submitted_at`). **Never returns** DOB, `documentNumber` unmasked, email, storage object keys, filesystem paths, or SAS/blob URLs. | `400` invalid status enum or pagination, `401`, `403` |
| `PATCH /api/admin/kyc/{kycId}/status` | Roles `ADMIN`, `KYC_REVIEWER`. `{kycId}` may be either a **submission ID** or a **case ID** (`KycReviewService.locateTarget` tries document ID first, then case ID resolving to its current submission). JSON `UpdateKycStatusRequest`: `status` (`@NotNull KycStatus`, only `VERIFIED`, `REJECTED`, or `RESUBMISSIONREQUIRED` accepted — others `400`), `rejectionReason` string (`@Size(max=2000)`; **required non-blank** for `REJECTED` and `RESUBMISSIONREQUIRED`, trimmed and stored as `customer_message` and sent in customer email `notes`), `reviewerNotes` string (`@Size(max=4000)`, stored in `internal_notes` only — **never emailed and never returned to applicant**), `expectedVersion` `Long` optional (`@PositiveOrZero`; if provided must equal `kyc_cases.version`). Reviewer UUID is always taken from `@AuthenticationPrincipal UserPrincipal.getId()`, never request body. | `200 OK` `KycReviewResponse`: `{caseId, submissionId, status, version, reviewedAt}`. Updates case, target submission, and `users.kyc_status` projection in one transaction; writes `STATUS_CHANGED` row to `kyc_audit_events` (reason column stores the customer-safe reason, truncated to 500 chars there) and enqueues `KYC_STATUS_CHANGED` user email (`VERIFIED` uses approved template; `REJECTED` rejected template; `RESUBMISSIONREQUIRED` falls into default `email-kyc-update` template with `status` and customer `notes`). | `400` illegal target status or missing/overlong reason, `403` reviewer reviewing their **own** KYC (`reviewerId.equals(user.getId())`) or role denied, `404` submission/case not found, `409` `CONFLICT` when target submission is no longer `current_document_id` (stale/superseded submission), case/doc status is not both `SUBMITTED`, or `expectedVersion` mismatches (`OptimisticLockingFailureException` also maps to `409` `CONCURRENT_MODIFICATION`). |
| `GET /api/admin/kyc/files/{documentId}/content?side=front` | Roles `ADMIN`, `KYC_REVIEWER`. `side` default `front`. | `200 OK` private binary stream with same `nosniff`, attachment disposition, and `no-store, private` headers as owner download. Streams any existing document's stored side (current or historical) and writes `DOCUMENT_DOWNLOADED` audit row. | `400` invalid `side`, `401`, `403`, `404` missing document/file/side |
| `POST /api/admin/kyc/files/{documentId}/download-url?side=front` | Roles `ADMIN`, `KYC_REVIEWER`; **CSRF required** (POST is not exempt). | `200 OK` `DownloadUrlResponse` `{url, expiresAt, externalUrl}` + `DOWNLOAD_URL_ISSUED` audit row. On Azure (`prod`) returns read-only SAS URL (`BlobSasPermission` `"r"`, content-disposition attachment) with TTL from `app.kyc.download-url-ttl` (default `2m`) capped at `5m`, `externalUrl: true`, and `expiresAt` set. On local storage returns `url: "/api/admin/kyc/files/{documentId}/content?side=<side>"`, `externalUrl: false`, `expiresAt: null` (the relative URL itself still requires an authenticated admin/reviewer request). | `400`, `401`, `403` (including CSRF), `404` missing document/side object key |

**Retention and immutability:** resubmitting after `RESUBMISSIONREQUIRED` (or after an allowed non-verified state transition) never deletes earlier submission rows or their stored objects. The prior current submission gets `is_current = false` and status `SUPERSEDED` (a prior `VERIFIED` status is not overwritten to `SUPERSEDED` in `KycSubmissionPersistence`, though only non-`VERIFIED` cases can reach submission), and a new immutable submission row with next `submission_number` is created. `kyc_audit_events` rows cannot be updated or deleted (database trigger and repository interface exposing only `save` and read methods). Note that audit history retention is append-only, while object storage/blob lifecycle policies remain an operational responsibility.

### User mint endpoints

Base path `/api/kesy` (`KesyController`), both methods `@PreAuthorize("isAuthenticated()")`.

`MintStatus` has **11 exact values**: `REQUESTED`, `PAYMENT_PENDING`, `PAYMENT_CONFIRMED`, `APPROVED`, `MINT_SUBMITTED`, `MINT_CONFIRMED`, `TRANSFER_SUBMITTED`, `COMPLETED`, `REJECTED`, `FAILED`, `RECONCILIATION_REQUIRED`.

| Method and path | Input | Success and response | Errors |
|---|---|---|---|
| `POST /api/kesy/mint` | Header `Idempotency-Key` optional: pattern `[A-Za-z0-9._:-]{1,128}` (invalid key -> `400` `BAD_REQUEST`). JSON `MintRequest`: `amountKes` `BigDecimal` (`@NotNull`, `@DecimalMin("1000000.00")`, `@Digits(integer=17, fraction=2)`), `walletId` `UUID` (`@NotNull`). Note body takes **`walletId`**, not `walletAddress`. | `201 Created` for a newly created mint, `200 OK` for an idempotent replay with matching payload hash. `MintResponse` fields: `{requestId, status, amountKes, paymentReference, paymentExpiresAt, transactionId}` — new mints have `status: "PAYMENT_PENDING"` and `transactionId: null`. | `400` `VALIDATION_FAILED` / `INVALID_MINT_AMOUNT` (below `MintProperties.minimumAmountKes` default `1,000,000.00` KES, more than 2 decimals, non-positive, scale-8 token overflow), `401`, `403` `KYC_NOT_VERIFIED` (account disabled or `kycStatus != VERIFIED`), `WALLET_NOT_VERIFIED` (wallet not `ACTIVE` verified), `WALLET_MISMATCH` (wallet owned by another user or network != `app.mint.network`), `404` wallet not found, `409` `CONFLICT` when same `Idempotency-Key` is reused with a different `(amountKes, walletId)` hash (or wallet bound to someone else surfaces 409 at challenge time). CSRF `403` applies. |
| `GET /api/kesy/mint/{requestId}` | Path `requestId` UUID; must belong to current user | `200 OK` `MintStatusResponse`: `{requestId, status, tokensMinted, dateInitiated, dateCompleted, paymentReference, paymentExpiresAt, version}`. `tokensMinted` is `0` (`BigDecimal.ZERO`) until chain confirmation sets `tokens_minted`; `dateInitiated` in this DTO is populated from `mint.createdAt` (`Instant`); `dateCompleted` is actual `completedAt` (`null` until `COMPLETED`). | `401`, `404` (including another user's mint ID — never leaks existence), `403` CSRF not applicable (GET safe method) |

Request creation (`MintRequestService.doRequestMint`):

- Runs in one transaction holding a `PESSIMISTIC_WRITE` lock on the `users` row, serializing concurrent mint requests by the same user.
- `paymentReference` is generated server-side as `"KESY-" + 16 uppercase hex chars` from a random UUID and is protected by partial unique index `uk_mints_payment_reference`; `payment_expires_at = now + app.mint.payment-window` (default `24h`). No treasury transaction ID is created.
- `tokens_amount` is `amountKes * app.mint.kes-to-token-rate` scaled to 8 decimal places (`RoundingMode.UNNECESSARY`). Row is saved in `REQUESTED`, audited `CREATED` (`null -> REQUESTED`), transitioned to `PAYMENT_PENDING` and audited `PAYMENT_WINDOW_STARTED`, with `MINT_STATUS_CHANGED` email outbox row enqueued — all in the same DB commit.
- With an `Idempotency-Key`, a lookup on `(user_id, client_idempotency_key)` (backed by partial unique index `uk_mints_user_client_idempotency`) returns the existing mint (`200`, HTTP `OK`, body reflects the mint's current status and `transactionId: null`) if SHA-256 of `"<scaledAmountKesPlain>|<walletId>"` matches `client_request_hash`, and throws `409` otherwise.

### Payment webhook endpoint

`POST /api/webhooks/payments/mint` (`PaymentWebhookController`): public URL rule (`permitAll`) and CSRF-exempt. Authenticity comes from HMAC rather than a user session.

- **Secret:** `app.mint.payment-webhook-secret` from `PAYMENT_WEBHOOK_SECRET`. If null/blank the endpoint throws `503` `SERVICE_UNAVAILABLE` (client receives static 5xx detail `"An unexpected error occurred. Please try again later."`).
- **Signature:** `X-Payment-Signature` header required, HMAC-SHA256 of the **exact raw request body bytes** (UTF-8) using the secret, encoded as hex (case-insensitive comparison; optional `sha256=` prefix stripped). Compared with `MessageDigest.isEqual` against expected hex. Missing or mismatched signature -> `401` `UNAUTHORIZED` (`application/problem+json`). Sign the exact serialized JSON string sent (whitespace and key order included).
- **Body (`PaymentWebhookRequest`, unknown JSON fields ignored — parsed via `objectMapper.readValue`, not bean `@Valid` binding, so controller and service run explicit checks):**
  - `mintId` (`UUID`, optional routing key)
  - `paymentReference` (`String`, **required non-blank on every webhook callback**; record also declares `@NotBlank @Size(max=100)`): the controller checks `paymentReference == null || isBlank()` and throws `400` `BadRequestException` (`BAD_REQUEST`, detail `"paymentReference, providerReceipt and paidAmountKes are required"`) **even when `mintId` is present**. The old fallback substituting `mint.paymentReference` when omitted has been removed. `PaymentConfirmationService.validateRequestBasics` also enforces non-blank `paymentReference`.
  - `providerReceipt` (`String`, required non-blank, max 100 chars; trimmed before service call)
  - `paidAmountKes` (`BigDecimal`, required non-null; service scales to 2 decimals via `scaleKesOrNull`, null/negative/scale overflow never matches expected amount)
  - `paidAt` (`Instant`, optional ISO-8601; defaults to server `Clock` instant on confirmation)
  - Malformed JSON -> `400` `BAD_REQUEST` (`"Malformed payment webhook JSON"`).
- **Lookup routing and reference match:**
  - If `payload.mintId() != null` -> `paymentConfirmationService.confirmProviderPaymentById(mintId, confirm)` (locks mint by ID, `404` if missing), passing the body `paymentReference` unchanged into `doConfirm`.
  - Else -> `paymentConfirmationService.confirmProviderPaymentByReference(payload.paymentReference().trim(), confirm)` (looks up `findByPaymentReference(trimmed)`, `404` if reference unknown, then locks row and also passes that reference into `doConfirm`).
  - In both cases, a non-matching `paymentReference` on a normal `PAYMENT_PENDING` confirmation is a reference mismatch: `doConfirm` transitions the mint to `RECONCILIATION_REQUIRED` with `failure_reason = PAYMENT_REFERENCE_MISMATCH` (without setting `provider_receipt`) and returns HTTP 200 with `MintWorkflowResponse.status = RECONCILIATION_REQUIRED`.
- Delegates with `actorId = null`, `actorType = "PAYMENT_PROVIDER"` and `paymentProvider = "MPESA"` (`payment_confirmed_by` stays `null` for webhook confirmations). Returns **`200 OK` with `MintWorkflowResponse` body** on successful confirmation, exact idempotent replay, and handled mismatch transitions — see the shared rules under [Admin mint endpoints](#admin-mint-endpoints).

### Admin mint endpoints

Base path `/api/admin/mints` (`AdminMintController`). URL authorization in `SecurityConfig` now applies specific subtree matchers **before** the broad `/api/admin/**` rule (all still combined with method `@PreAuthorize`, so both must pass):

- `/api/admin/mints/*/reconcile` and `/api/admin/mints/*/payments/confirm` -> URL `hasRole("ADMIN")`
- `/api/admin/mints/*/approve` and `/api/admin/mints/*/reject` -> URL `hasAnyRole("ADMIN", "MINT_APPROVER")`
- `/api/admin/mints/*/execute` -> URL `hasAnyRole("ADMIN", "MINT_EXECUTOR")`
- Remaining `/api/admin/mints` paths (`GET` list, `audit-events`, `execution-attempts`) hit broad `/api/admin/**` URL rule (4 staff roles `ADMIN`, `MINT_APPROVER`, `MINT_EXECUTOR`, `KYC_REVIEWER`), then method `@PreAuthorize` narrows them to the 3 mint roles below — a `KYC_REVIEWER` on those list/audit GET endpoints passes the URL filter and is denied `403` by method security inside MVC.

Mutating endpoints require CSRF. Role column below shows effective access (URL and method roles agree for `approve`/`reject`/`execute`/`reconcile`/`payments/confirm`).

| Method and path | Roles (URL + `@PreAuthorize`) | Request parameters / body | Success status and response |
|---|---|---|---|
| `GET /api/admin/mints` | `ADMIN`, `MINT_APPROVER`, `MINT_EXECUTOR` (via method `@PreAuthorize` on broad `/api/admin/**`) | `status` optional `MintStatus` enum name; `page` default `0` (`@Min(0)`); `size` default `20` (`@Min(1) @Max(100)`). Sorted `createdAt` desc, `id` asc. | `200 OK` `Page<MintAdminResponse>`: `requestId`, `userId`, `userEmail`, `walletAddress`, `amountKes`, `status`, `dateInitiated` (LocalDate), `treasuryTransactionId` (legacy column, null on new requests), `createdAt`, `version`, `tokensAmount`, `tokensMinted`, `paymentReference`, `paymentExpiresAt`, `approverId`, `approvedAt`, `executorId`, `executionStartedAt`, `completedAt`, `mintTransactionId`, `transferTransactionId`, `failureReason`, `rejectionReason`. `AdminMintResponse` is admin/mint-staff scoped (`userEmail` is included for those three roles). |
| `POST /api/admin/mints/{mintId}/approve` | `ADMIN`, `MINT_APPROVER` | JSON body **optional** (`@RequestBody(required=false)`): `ApproveMintRequest` `{notes: string (max 1000), expectedVersion: Long (>=0)}`. `notes` is internal audit metadata only and is **never emailed** to customers. | `200 OK` `MintWorkflowResponse`. Requires current status `PAYMENT_CONFIRMED` and non-blank `providerReceipt`, checks `expectedVersion` if non-null, rechecks wallet `ACTIVE` verified + owner + network match, sets `approverId` (from token) and `approvedAt` (`Clock`), moves to `APPROVED`, audits `MINT_APPROVED` (notes as audit reason, `approverId` metadata), queues `MINT_STATUS_CHANGED` email with fixed safe message. **Never calls the chain SDK.** Errors: `409` `MINT_INVALID_TRANSITION` / `CONFLICT` (stale `expectedVersion`), `403` `WALLET_NOT_VERIFIED`/`WALLET_MISMATCH`, `404`. |
| `POST /api/admin/mints/{mintId}/reject` | `ADMIN`, `MINT_APPROVER` | JSON `RejectMintRequest`: `reason` string (`@NotBlank @Size(max=500)`) — customer-safe and **emailed** to user; `expectedVersion` optional `Long` (`>=0`). | `200 OK` `MintWorkflowResponse`. Allowed only from `REQUESTED`, `PAYMENT_PENDING`, or `PAYMENT_CONFIRMED`. Sets `rejectionReason`, moves to terminal `REJECTED`, audits `MINT_REJECTED` with `metadata_json.refundRequired=true` when rejected from `PAYMENT_CONFIRMED` (no automatic fiat refund execution — refund is a finance process), emails customer-safe reason. Errors: `400` missing/oversized reason, `409` `MINT_INVALID_TRANSITION` / `CONFLICT` (stale version), `404`. |
| `POST /api/admin/mints/{mintId}/execute` | `ADMIN`, `MINT_EXECUTOR` | JSON body **optional**: `ExecuteMintRequest` `{expectedVersion: Long (>=0)}`. Accepts **no amount or destination** — both come from DB `Mint`. | `200 OK` `MintWorkflowResponse` (returns current state for repeated calls while `MINT_SUBMITTED`/`TRANSFER_SUBMITTED` or `COMPLETED`, after four-eyes check). Executes at most the next single leg (`MINT` from `APPROVED`, `TRANSFER` from `MINT_CONFIRMED`). Errors: `403` `FORBIDDEN` if caller is the approver (four-eyes checked before metadata hard-stops), `409` `CONFLICT` from hard-stops (MINT leg missing `approverId`/`approvedAt`/`providerReceipt`), stale `expectedVersion`, or `MINT_INVALID_TRANSITION` from wrong status, `403` `WALLET_NOT_VERIFIED`/`WALLET_MISMATCH` from wallet gate, `404`. |
| `POST /api/admin/mints/{mintId}/reconcile` | `ADMIN` only (`hasRole("ADMIN")` at URL and on `MintWorkflowService.reconcile`) | JSON `ReconcileMintRequest` (4 fields): `targetStatus` `MintStatus` (`@NotNull`), `expectedVersion` `Long` optional (`@PositiveOrZero`), `reason` string (`@NotBlank @Size(max=500)`), `tokensMinted` `BigDecimal` **optional** (`@Positive @Digits(integer = 11, fraction = 8)`). If `tokensMinted` omitted, service uses stored `mint.tokensMinted`. | `200 OK` `MintWorkflowResponse` when guards pass. Allowed **only from** `RECONCILIATION_REQUIRED` and only to the **5** transition-table targets: `PAYMENT_PENDING`, `PAYMENT_CONFIRMED`, `MINT_CONFIRMED`, `COMPLETED`, `FAILED`. Each target has specific evidence guards returning `409` (`CONFLICT`) on missing/mismatched evidence (detailed below). Illegal target transitions (including `APPROVED`, `MINT_SUBMITTED`, `TRANSFER_SUBMITTED`, `REJECTED`, `RECONCILIATION_REQUIRED`) fail with `409` `MINT_INVALID_TRANSITION`. `reason` blank or `targetStatus` null -> `400` (`BAD_REQUEST` from service or `VALIDATION_FAILED` from bean validation). |
| `POST /api/admin/mints/{mintId}/payments/confirm` | `ADMIN` only | JSON `ConfirmMintPaymentRequest`: `paymentReference` string (`@NotBlank @Size(max=100)` — required), `providerReceipt` string (`@NotBlank @Size(max=100)` — required), `paidAmountKes` `BigDecimal` (`@NotNull @Digits(integer=17, fraction=2)` — required), `paidAt` `Instant` optional. | `200 OK` `MintWorkflowResponse`. Exact match records `providerReceipt`, `paidAmountKes`, `paidAt` (defaults now), `paymentConfirmedBy = admin UUID`, `paymentProvider = "MANUAL_VERIFIED"`, moves `PAYMENT_PENDING -> PAYMENT_CONFIRMED`, audits `PAYMENT_CONFIRMED`, queues email. Mismatch returns **`200 OK` with body `status = RECONCILIATION_REQUIRED`**. Exact idempotent replay (same receipt + matching amount + matching reference) returns `200` unchanged; conflicting replay payload with same receipt but different amount/reference throws `409` `CONFLICT`. Other errors: `400`, `401`, `403`, `404`, `409` `MINT_INVALID_TRANSITION` for non-pending source or `409` `CONFLICT` if mint already confirmed with a different receipt. |
| `GET /api/admin/mints/{mintId}/audit-events` | `ADMIN`, `MINT_APPROVER`, `MINT_EXECUTOR` (method rule) | Path `mintId` UUID | `200 OK` JSON array of `MintAuditEventResponse` (first 100 ordered `createdAt` ascending, `PageRequest.of(0, 100)` in `MintWorkflowService.getAuditEvents`): `{id, fromStatus, toStatus, eventType, actorId, actorType, attemptId, reason, metadataJson, traceId, createdAt}`. `404` if mint does not exist. Scoped to those 3 admin/mint roles (and gated by broad `/api/admin/**` URL rule). |
| `GET /api/admin/mints/{mintId}/execution-attempts` | `ADMIN`, `MINT_APPROVER`, `MINT_EXECUTOR` (method rule) | Path `mintId` UUID | `200 OK` JSON array of `MintExecutionAttemptResponse` ordered `startedAt` ascending: `{id, mintId, step, idempotencyKey, requestHash, status, attemptCount, transactionId, responseBody, lastError, nextPollAt, lastPolledAt, startedAt, updatedAt, version}` (`responseBody` capped 2000 chars, `lastError` 500). `404` if mint missing. Scoped to those 3 roles. |

`MintWorkflowResponse` fields (returned by all workflow command endpoints above):

```text
requestId, status, version, amountKes, tokensAmount, tokensMinted,
paymentReference, paymentExpiresAt, approverId, approvedAt, executorId, executionStartedAt,
mintTransactionId, transferTransactionId, providerReceipt, paymentConfirmedBy, paidAt,
completedAt, failureReason, rejectionReason, statusBeforeReconciliation, restrictionEndDate, createdAt
```

#### Payment confirmation rules (`PaymentConfirmationService`)

Both manual and webhook entry points call `validateRequestBasics` first: `paymentReference` non-blank, `providerReceipt` non-blank and `<= 100` chars, and `paidAmountKes` non-null are mandatory (`400` `BAD_REQUEST` otherwise). Then `doConfirm` runs inside a `@Transactional` method after locking the mint row with `findByIdForUpdate` (`PESSIMISTIC_WRITE`), in this exact order:

1. **Idempotent replay of an already-recorded receipt** (`receipt.equals(mint.getProviderReceipt())` and mint status is neither `PAYMENT_PENDING` nor `RECONCILIATION_REQUIRED`):
   - Succeeds as a no-op returning `200` current state **only if** `validPaidAmount` (request `paidAmountKes` scaled to 2 decimals via `scaleKesOrNull`) is non-null and `compareTo(mint.getPaidAmountKes()) == 0` (stored `paidAmountKes` must be non-null) **and** trimmed request `paymentReference` equals stored `paymentReference` ignoring case.
   - If the replay payload has a **different amount or different `paymentReference`** for the same receipt, it throws `ConflictException` (`409` `CONFLICT`, `"Conflicting replay payload for an already-recorded provider receipt"`) — the transaction rolls back and the original confirmed payment is left unchanged. This applies to both manual admin replays and webhook replays (webhook returns `409` problem JSON, not `200`, for conflicting replay payloads).
2. **Duplicate receipt on another mint:** `findByProviderReceipt(receipt)` finds a different mint:
   - If current mint already in `RECONCILIATION_REQUIRED` -> returns `mint` unchanged (`200`).
   - Else if current mint status in `PAYMENT_ALREADY_CONFIRMED_STATUSES` (`PAYMENT_CONFIRMED`, `APPROVED`, `MINT_SUBMITTED`, `MINT_CONFIRMED`, `TRANSFER_SUBMITTED`, `COMPLETED`) -> `409` `CONFLICT` (rolls back).
   - Else (e.g. `PAYMENT_PENDING`) validates state transition, sets `statusBeforeReconciliation`, `paidAmountKes` (`validPaidAmount` or null), `failureReason = DUPLICATE_PROVIDER_RECEIPT`, transitions to `RECONCILIATION_REQUIRED`, audits `PAYMENT_DUPLICATE_RECEIPT` with `providerReceipt`, `conflictingMintId`, `paidAmountKes` metadata. Does **not** set `provider_receipt` on the losing mint. Returns HTTP 200 with body `status = RECONCILIATION_REQUIRED`. Unique partial index `uk_mints_provider_receipt` (`WHERE provider_receipt IS NOT NULL`) enforces at DB level that two mints never store the same non-null receipt.
3. **Already confirmed with a different receipt:** if current status in `PAYMENT_ALREADY_CONFIRMED_STATUSES` -> `409` `CONFLICT`.
4. **Source state check:** only `PAYMENT_PENDING` may proceed to fresh confirmation; otherwise throws `InvalidMintStatusTransitionException` (`409` `MINT_INVALID_TRANSITION`).
5. **Exact reference/amount match:** `expectedRef` (stored trimmed, non-empty) equals received trimmed reference ignoring case, and `validPaidAmount != null && validPaidAmount.compareTo(mint.getAmountKes()) == 0` (so `1000000.00` equals `1000000.0`). On match: sets `providerReceipt` (trimmed), `paidAmountKes` (`validPaidAmount`), `paidAt` (request `paidAt` or `now(clock)`), `paymentConfirmedBy` (admin UUID or null for webhook), `paymentProvider` (`MANUAL_VERIFIED` or `MPESA`), clears `failureReason`, transitions `PAYMENT_PENDING -> PAYMENT_CONFIRMED`, audits `PAYMENT_CONFIRMED` with metadata `providerReceipt`, `paidAmountKes`, `paymentProvider`, and enqueues customer `MINT_STATUS_CHANGED` email (`mint-payment-confirmed:{mintId}`).
6. **Mismatch:** on `!referenceMatches || !amountMatches`, sets `statusBeforeReconciliation = PAYMENT_PENDING`, `paidAmountKes` (`validPaidAmount`, or null if invalid scale/negative), `failureReason = PAYMENT_REFERENCE_MISMATCH` (when reference mismatched) or `PAYMENT_AMOUNT_MISMATCH` (when only amount mismatched), transitions to `RECONCILIATION_REQUIRED`, audits `PAYMENT_CONFIRMATION_MISMATCH` (metadata includes received/expected reference and amounts and receipt — note `provider_receipt` column itself is **not** set on the mint), and returns **HTTP 200** with `MintWorkflowResponse.status = RECONCILIATION_REQUIRED`.

Why HTTP 200 on mismatch is intentional: payment confirmation accepted and recorded an audited reconciliation observation on the mint aggregate without crediting it. The workflow outcome is carried in the body (`status: "RECONCILIATION_REQUIRED"`, `failureReason`), distinguishing handled business holds from malformed input (`400`), unauthorized HMAC (`401`), forbidden role (`403`), missing mint (`404`), or conflicting replay/state (`409`). Repeating concurrent confirmations is serialized by the mint row lock.

#### Execution four-eyes, hard-stops and claim transaction

`MintExecutionService.execute` is not transactional itself; it calls `MintExecutionTransactions.claimNextStep` (TX 1, commits before HTTP), performs SDK HTTP outside a transaction, then calls outcome methods (outcome TXs).

Inside `claimNextStep` (all under `findByIdForUpdate` lock on `Mint`):

1. Checks `expectedVersion` via `MintWorkflowService.checkExpectedVersion` (mismatch -> `409` `CONFLICT`).
2. Early idempotent returns:
   - `status == COMPLETED` -> returns current state (`shouldExecute=false`).
   - `status == MINT_SUBMITTED || TRANSFER_SUBMITTED` -> checks four-eyes first for human caller (`requireActor` and (`executorId == null` or `executorId.equals(approverId)`) -> `403` `ForbiddenException`), otherwise returns current state (`shouldExecute=false`, no second SDK POST).
3. Selects `step`:
   - `APPROVED` -> `MintStep.MINT`
   - `MINT_CONFIRMED` -> `MintStep.TRANSFER`, after verifying `tokensMinted != null && tokensMinted.compareTo(tokensAmount) == 0` — mismatch calls `flagReconciliation(..., "MINTED_AMOUNT_MISMATCH", ...)` (moves mint to `RECONCILIATION_REQUIRED` with `failureReason = MINTED_AMOUNT_MISMATCH`) and returns current state with no HTTP call.
   - Any other status -> throws `409` `MINT_INVALID_TRANSITION` (`InvalidMintStatusTransitionException`).
4. **Four-eyes check runs before MINT metadata hard-stops:** if `(requireActor && executorId == null) || (executorId != null && executorId.equals(mint.getApproverId()))` -> `ForbiddenException` (`403` `FORBIDDEN`, detail `"Approver and executor must be different principals"`). Because this precedes step 5, self-execution by the approver **always returns 403**, even if approval metadata or receipt were somehow missing.
5. **MINT leg execution hard-stops** (when `step == MintStep.MINT`, still inside the lock, before wallet check and HTTP):
   - `approverId == null || approvedAt == null` -> `ConflictException` (`409` `CONFLICT`, `"Approved mint is missing approver identity or approval timestamp"`).
   - `providerReceipt == null || isBlank()` -> `ConflictException` (`409` `CONFLICT`, `"Cannot execute mint without a confirmed payment receipt"`).
6. `MintConventions.verifyWallet(mint.getWallet(), mint.getUser().getId(), mintProperties.network())` re-checks wallet ownership, `status == ACTIVE` and `isVerified()` (`verified_at` non-null), non-blank address, and normalized network == `app.mint.network` (`403` `WALLET_NOT_VERIFIED` / `WALLET_MISMATCH`).
7. `attemptRepository.findByMintIdAndStep(mintId, step)` — existing attempt returns current state with `shouldExecute=false` (plus `UNIQUE(mint_id, step)` DB constraint `uk_mint_attempt_step`).
8. Persists `MintExecutionAttempt` with deterministic `idempotencyKey` (`kesy-mint-{mintId}` or `kesy-transfer-{mintId}`), `requestHash` = SHA-256 of `step|amount|destination|idempotencyKey`, `status = IN_FLIGHT`, `attemptCount = 1`, `startedAt = now`, `nextPollAt = now + sdk.readTimeout + 5s`, `version = 0`; sets `executorId` on MINT leg and `executionStartedAt` if null; transitions to `MINT_SUBMITTED` or `TRANSFER_SUBMITTED`, writes audit event with `attemptId` and metadata, and commits.
9. HTTP outside TX via `AdminMintService`:
   - MINT -> `POST {sdk.url}/api/mint` with `AdminMintRequest` JSON `{"amount": "<tokensAmount stripped>"}`.
   - TRANSFER -> `POST {sdk.url}/api/token/transfer` with `AdminTransferRequest` JSON `{"amount": "<tokensAmount stripped>", "targetAccountId": "<DB wallet.walletAddress>"}` (`@JsonProperty("targetAccountId")`).
   - Headers: `Content-Type: application/json`, `Origin: <sdk.url>`, `Authorization: Bearer <sdk-api-key>`, `Idempotency-Key: <key>`, `X-Request-ID: <key>`. `RestClientConfig` connect timeout 5s, read timeout 20s (from `sdk.*`), no redirect following. No Resilience4j retries on POSTs.
   - `HttpClientErrorException` (4xx) -> `SdkDefinitiveRejectionException` -> outcome TX marks attempt `FAILED_FINAL`, `lastError = SDK_REJECTED_HTTP_<status>`, `nextPollAt = null` and moves mint `*_SUBMITTED -> RECONCILIATION_REQUIRED` (never `FAILED`). `HttpServerErrorException` (5xx), `ResourceAccessException` (network/timeout), other `RestClientException` -> `SdkAmbiguousOutcomeException` / client error -> attempt `UNKNOWN` and mint stays `*_SUBMITTED`.

#### Fail-closed external SDK confirmation contract (`MintExecutionTransactions`, `AdminMintService`)

The system **never infers confirmation from a bare/status-less body, a generic `"id"` field, or a status-only response without a chain transaction ID**:

- **Transaction ID extraction (`AdminMintService.extractTransactionId`):** accepts **only** `transactionId`, `transaction_id`, `hash`, `txHash`, or `transactionHash` (first non-blank string among them). Generic `"id"` is **no longer** accepted.
- **POST HTTP outcome parsing (`recordHttpOutcome` and private `parseBody`):**
  - `status` is read **only** from the JSON `status` field (trimmed and uppercased with `Locale.ROOT`, blank treated as missing `null`). `operationStatus`/`state` aliases are used only on the status-GET path, not POST body parsing.
  - `amount` on POST body parsing (`parseBody`) uses `AdminMintService.extractAmount`, which checks `"amount"`, `"tokenAmount"`, or `"tokensAmount"` (`new BigDecimal(trimmed)`, parse failure -> null).
  - Exact evaluation order in `recordHttpOutcome`:
    1. `responseBody` null/blank -> `recordUnknownInternal(..., "EMPTY_SDK_RESPONSE", ...)` (attempt `UNKNOWN`, mint stays `*_SUBMITTED`, `EXECUTION_OUTCOME_UNKNOWN` audit).
    2. Not a valid JSON object -> attempt `UNKNOWN` `lastError = "MALFORMED_SDK_RESPONSE"`, mint stays `*_SUBMITTED`.
    3. `status` in `PENDING_STATES` (`PENDING`, `PROCESSING`, `SUBMITTED`, `ACCEPTED`, `IN_PROGRESS`, `QUEUED`) -> attempt stays `IN_FLIGHT` (unless already `SUCCEEDED`), `transactionId` on **attempt row only** updated if `txId` extracted, `responseBody` saved (max 2000), `lastError` cleared, `nextPollAt` scheduled by backoff `min(120, 15 * min(max(attemptCount, 1), 8))` seconds; mint stays `*_SUBMITTED`, `tokensMinted` unchanged.
    4. `status` in `FAILED_STATES` (`FAILED`, `REJECTED`, `CANCELLED`, `CANCELED`) -> `recordDownstreamFailureInternal`: attempt `FAILED_FINAL`, `lastError = SDK_OPERATION_<status>`, mint `*_SUBMITTED -> RECONCILIATION_REQUIRED` (`failureReason` same `SDK_OPERATION_<status>`, audit `EXECUTION_DOWNSTREAM_FAILED`).
    5. `txId == null` -> `recordUnknownInternal(..., "MISSING_TRANSACTION_ID", ...)` (attempt `UNKNOWN`, mint stays `*_SUBMITTED`). **This check precedes the status-unknown branch**, so a response with no chain txId gets `MISSING_TRANSACTION_ID` even if status was confirmed or missing.
    6. `status` in `CONFIRMED_STATES` (`CONFIRMED`, `COMPLETED`, `SUCCESS`, `SUCCEEDED` — case-insensitive via uppercasing) -> calls `applyConfirmation(attemptId, txId, amount, responseBody, now)` (see MINT leg amount rules below).
    7. Otherwise (`txId` present but `status` missing/blank or unrecognized, e.g. `"OK"` or `"DONE"` or `"PENDING "` handled trimmed — non-listed text like `"PARTIAL"`): `recordUnknownInternal` with `lastError = "MISSING_SDK_STATUS"` when `status == null` or `"UNRECOGNIZED_SDK_STATUS"` when non-null unrecognized status. Attempt is `UNKNOWN`, **mint stays `MINT_SUBMITTED`/`TRANSFER_SUBMITTED`** — never `FAILED`, never confirmed — with `EXECUTION_OUTCOME_UNKNOWN` audit.
- **Status lookup GET (`AdminMintService.getOperationStatus(idempotencyKey)`):**
  - URL: `{sdk.url}` + `sdk.status-path` (default `/api/operations/{key}`) with URL-encoded `{key}` via `UriUtils.encodePathSegment`; sends `Origin` and `Authorization: Bearer` headers.
  - HTTP 404 -> `SdkOperationStatus.notFoundStatus()` (`known=false, notFound=true, status="NOT_FOUND"`). Other 4xx -> `SdkDefinitiveRejectionException` (caught by scheduler's `catch (RuntimeException)` -> `recordPollWithoutProgress(true, true)` — **scheduler does not fail the mint on status-lookup 4xx**, it treats it as poll without progress). 5xx/network/`RestClientException` -> `SdkAmbiguousOutcomeException` (same scheduler catch -> poll without progress).
  - Parsed JSON object: `status` read from `status`, `operationStatus`, or `state` via `firstText` (first non-blank string, trimmed, uppercased); **when absent, `status` becomes `"UNKNOWN"` — it no longer infers `CONFIRMED` from presence of a txId**. `txId` via `extractTransactionId` (the same 5 explicit chain fields, not `id`), `amount` via `AdminMintService.extractAmount` which checks **`amount`, `tokenAmount`, or `tokensAmount`** (shared by POST `parseBody` and status-GET lookup).
  - `SdkOperationStatus` has private sets `CONFIRMED_STATES` (`CONFIRMED`, `COMPLETED`, `SUCCESS`, `SUCCEEDED`), `PENDING_STATES`, `FAILED_STATES`; `isConfirmed()`/`isPending()`/`isFailed()` require `known == true` and uppercase membership in the corresponding set.
- **MINT leg `applyConfirmation` branches** (in exact code order, after explicit txId exists):
  1. Already `MINT_CONFIRMED` and `cleanTxId` equals stored `mintTransactionId` -> if attempt not already `SUCCEEDED`, marks attempt `SUCCEEDED`; returns mint unchanged (idempotent).
  2. Mint status `MINT_SUBMITTED` and `reportedAmount == null` (confirmed status and real txId, but token amount missing/unparseable) -> **records chain evidence on the mint**: sets `mint.mintTransactionId = cleanTxId`, sets attempt `status = UNKNOWN`, `attempt.transactionId = cleanTxId`, `responseBody` (truncated 2000), `lastError = "MINTED_AMOUNT_UNVERIFIED"`, `lastPolledAt = now`, `updatedAt = now`, and calls `flagReconciliation(mint, "MINTED_AMOUNT_UNVERIFIED", null, "SYSTEM", ...)` moving mint `MINT_SUBMITTED -> RECONCILIATION_REQUIRED` with `failureReason = MINTED_AMOUNT_UNVERIFIED` and `statusBeforeReconciliation = MINT_SUBMITTED` plus `MINT_RECONCILIATION_FLAGGED` audit. `tokensMinted` is **not** set and attempt is **not** marked `SUCCEEDED`. Operator must verify actual minted amount on the Hedera ledger and call `/reconcile` with `targetStatus = MINT_CONFIRMED` and explicit `tokensMinted` matching `tokensAmount` to release the flow.
  3. Mint status `MINT_SUBMITTED` and `reportedAmount != null && reportedAmount.compareTo(tokensAmount) != 0` -> attempt `UNKNOWN` with `lastError = "MINTED_AMOUNT_MISMATCH"` (no `attempt.transactionId` or `mintTransactionId` set by this branch), `flagReconciliation` moves mint to `RECONCILIATION_REQUIRED` with `failureReason = MINTED_AMOUNT_MISMATCH` (metadata message records reported vs expected amounts).
  4. Late chain confirmation — mint status is neither `MINT_SUBMITTED` nor the idempotent `MINT_CONFIRMED` case above (for example mint is in `RECONCILIATION_REQUIRED`, including `MINTED_AMOUNT_UNVERIFIED` or `MINTED_AMOUNT_MISMATCH` holds):
     - Sets `mint.mintTransactionId` if currently null, marks attempt `SUCCEEDED` (`transactionId` and truncated `responseBody`, clears `lastError` and `nextPollAt`).
     - If `reportedAmount != null && reportedAmount.compareTo(tokensAmount) == 0`, sets `mint.tokensMinted = reportedAmount.setScale(8, RoundingMode.UNNECESSARY)` (from the **verified reported amount**). Else if `mint.tokensMinted` is still null, sets `mint.failureReason = "MINTED_AMOUNT_UNVERIFIED"` (leaving mint in hold for review).
     - **Keeps mint in its current status** (e.g. `RECONCILIATION_REQUIRED` — never auto-confirms a held mint). If attempt wasn't already `SUCCEEDED`, audits `LATE_CHAIN_CONFIRMATION_OBSERVED` with `transactionId` metadata. `recordPollWithoutProgress` also skips attempts/mints already `SUCCEEDED`/`COMPLETED` appropriately and `applyConfirmation` only runs from confirmed chain/status-GET paths.
  5. Normal confirmation — mint `MINT_SUBMITTED` and non-null `reportedAmount` equals `tokensAmount`: marks attempt `SUCCEEDED` with `cleanTxId` and `responseBody`, sets `mint.mintTransactionId = cleanTxId` and `mint.tokensMinted = reportedAmount.setScale(8, RoundingMode.UNNECESSARY)` (**from verified reported amount, never copied from request `amountKes` or `tokensAmount` without verification**), transitions to `MINT_CONFIRMED`, writes `MINT_CONFIRMED` audit with `transactionId` metadata, and enqueues customer email.
- **TRANSFER leg `applyConfirmation`:** requires non-blank `txId` from explicit chain field and reached via explicit confirmed status (`recordHttpOutcome`) or confirmed status lookup (`recordChainConfirmation`). Idempotent if already `COMPLETED` with same `transferTransactionId`. From `TRANSFER_SUBMITTED`: marks attempt `SUCCEEDED`, sets `transferTransactionId = cleanTxId`, `completedAt = now`, `restrictionEndDate = LocalDate.now(clock).plusDays(AppConstants.RESTRICTION_DAYS)` (`45` days), transitions to `COMPLETED`, audits `MINT_COMPLETED` (with `transactionId` and `restrictionEndDate` metadata), enqueues customer email. Late confirmation outside `TRANSFER_SUBMITTED` sets `transferTransactionId` if null, marks attempt `SUCCEEDED`, audits `LATE_CHAIN_CONFIRMATION_OBSERVED`, and leaves mint status unchanged.

> **Operational requirement — verify external SDK contract before production cutover:** these fail-closed checks rely on exact field names and values returned by the deployed token SDK service: POST body `status` (`CONFIRMED`/`COMPLETED`/`SUCCESS`/`SUCCEEDED`, pending/failed sets), explicit chain transaction ID field (`transactionId`, `transaction_id`, `hash`, `txHash`, or `transactionHash` — **not** generic `id`), token amount field (`amount` on POST parsing; `amount`/`tokenAmount`/`tokensAmount` on status lookup), and the status endpoint `sdk.status-path` (`/api/operations/{key}` default) and its status field (`status`/`operationStatus`/`state`). If the deployed SDK uses different field names or does not return the minted `amount`, confirmation will fail closed into `UNKNOWN` `*_SUBMITTED` attempts (polling until timeout) or `RECONCILIATION_REQUIRED` (`MINTED_AMOUNT_UNVERIFIED` / `MINTED_AMOUNT_MISMATCH`). Operators must verify the actual SDK contract before enabling automated production cutover rather than loosening checks blindly.

#### Reconciliation scheduler, polling timeouts and payment expiry

`MintReconciliationScheduler` is conditional on `app.mint.reconciliation-enabled=true` (`havingValue="true", matchIfMissing=false`; `true` in `prod`, `false` by default in dev/test). Scheduled on `app.mint.reconciliation-interval` (default `30s`), it processes up to 50 due attempts (`status IN (IN_FLIGHT, UNKNOWN)` with `nextPollAt <= now`) and up to 50 expired `PAYMENT_PENDING` payment windows per run.

Per-attempt decision in `MintReconciliationScheduler.processAttempt`:

- Exception from `getOperationStatus`, null `status`, or unrecognized non-pending/non-failed status (e.g. `"UNKNOWN"` status text from missing `status` field) -> `recordPollWithoutProgress(attemptId, markUnknown=true, checkTimeout=true)` with default timeout reason `EXECUTION_OUTCOME_UNKNOWN_TIMEOUT`.
- `notFound()` (status endpoint HTTP 404):
  - `sdk.idempotency-guaranteed=true`: calls `prepareSafeRetry` under lock — if attempt not `SUCCEEDED`, mint still `*_SUBMITTED`, `nextPollAt` due, and age < `unknown-outcome-timeout`, increments `attemptCount` and sets a new lease `nextPollAt = now + max(pollBackoffSeconds(attemptCount), sdk.readTimeout + 5s)` **so another scheduler instance cannot re-POST while this HTTP retry may still be awaiting its response**. Then runs `executeHttpRetry` reusing the **same** persisted `idempotencyKey`. If `prepareSafeRetry` returns null (due/not found lock conditions, age >= timeout which triggers `flagUnknownTimeout` with `EXECUTION_OUTCOME_UNKNOWN_TIMEOUT`, or not due), runs `recordPollWithoutProgress(true, true)`.
  - Default `sdk.idempotency-guaranteed=false`: never re-POSTs blindly; calls `recordPollWithoutProgress(true, true)`.
- `status.isConfirmed()` (`known=true` and `status` in confirmed set):
  - Non-blank `transactionId` -> `recordChainConfirmation(attemptId, txId, status.amount(), rawBody)` which calls `applyConfirmation` with the same `MINTED_AMOUNT_UNVERIFIED` / `MINTED_AMOUNT_MISMATCH` amount guards on MINT leg and late-confirmation semantics.
  - Missing/blank `transactionId` -> `recordPollWithoutProgress(true, true)`.
- `status.isPending()` -> `recordPollWithoutProgress(attemptId, markUnknown=false, checkTimeout=true, timeoutReason="EXECUTION_PENDING_TIMEOUT")`:
  - Below `unknown-outcome-timeout` age: keeps attempt `IN_FLIGHT` (`markUnknown=false`), updates `lastPolledAt` and `nextPollAt` (backoff 15–120s formula) — no error set.
  - **At or beyond `unknown-outcome-timeout` age (default 15m):** `flagUnknownTimeout` sets attempt `status = UNKNOWN`, `lastError = "EXECUTION_PENDING_TIMEOUT"`, `nextPollAt = now + 60s`, and transitions mint `*_SUBMITTED -> RECONCILIATION_REQUIRED` with `failureReason = EXECUTION_PENDING_TIMEOUT` and `statusBeforeReconciliation` set to prior submitted status. Audit event type written by `flagUnknownTimeout` is `EXECUTION_UNKNOWN_OUTCOME_TIMEOUT` (with `idempotencyKey` metadata). There is **no infinite unescalated `PENDING` polling**.
- `status.isFailed()` -> `recordDownstreamFailure(attemptId, status.status())` -> attempt `FAILED_FINAL`, mint `RECONCILIATION_REQUIRED` (`SDK_OPERATION_<status>`).
- All timeout-checked paths leave `RECONCILIATION_REQUIRED` (never `FAILED`) on timeout. When reconciliation is disabled (dev default), the scheduler never runs and mints remain in their current status until manual operator action.

**`flagReconciliation` preservation invariant:** `flagReconciliation(mint, reason, ...)` always updates `failureReason` to the new reason and writes a `MINT_RECONCILIATION_FLAGGED` audit event, but only sets `statusBeforeReconciliation` and calls `stateMachine.transition(..., RECONCILIATION_REQUIRED)` when `mint.getStatus() != RECONCILIATION_REQUIRED`. Repeated flags on a mint **already** in `RECONCILIATION_REQUIRED` therefore preserve the **original** `statusBeforeReconciliation` (important for the `PAYMENT_PENDING` reopen guard below).

**Payment window expiry:** the same scheduler sweeps expired `PAYMENT_PENDING` mints past `payment_expires_at` via `PaymentConfirmationService.expirePaymentIfDue` (`PESSIMISTIC_WRITE` lock, re-checks status/due time, transitions `PAYMENT_PENDING -> FAILED` with `failureReason = PAYMENT_WINDOW_EXPIRED`, `SYSTEM` audit and customer email). Because it runs inside `MintReconciliationScheduler`, payment windows are not auto-expired when `app.mint.reconciliation-enabled=false`.

#### Manual reconciliation (`MintWorkflowService.reconcile`)

`POST /api/admin/mints/{mintId}/reconcile` (`ADMIN` role at URL and `@PreAuthorize("hasRole('ADMIN')")` on both controller and `MintWorkflowService` method), `@Transactional` and locks the mint with `findByIdForUpdate`:

1. Input preconditions:
   - `request` null or `reason` null/blank -> `400` `BadRequestException` (`BAD_REQUEST`); bean validation also checks `@NotBlank @Size(max=500)` and `targetStatus` `@NotNull` (`400` `VALIDATION_FAILED` on HTTP entry). Service also checks `targetStatus == null` -> `400`.
   - `checkExpectedVersion(mint, request.expectedVersion())` — non-null `expectedVersion` must equal `mint.getVersion()` else `409` `CONFLICT`.
   - Mint status must be `RECONCILIATION_REQUIRED` else `409` `MINT_INVALID_TRANSITION` (`InvalidMintStatusTransitionException`).
   - `targetStatus` cannot be `RECONCILIATION_REQUIRED` and must satisfy `stateMachine.canTransition(RECONCILIATION_REQUIRED, target)`. **The only permitted targets are 5:** `PAYMENT_PENDING`, `PAYMENT_CONFIRMED`, `MINT_CONFIRMED`, `COMPLETED`, `FAILED`. `APPROVED`, `MINT_SUBMITTED`, and `TRANSFER_SUBMITTED` are **not** permitted targets — reconcile cannot bypass `approve()` four-eyes or fabricate `*_SUBMITTED` states that have no pollable execution attempt row. Disallowed targets throw `409` `MINT_INVALID_TRANSITION`.

2. Target-specific evidence guards (all failures below throw `ConflictException` -> **HTTP `409`** with problem code `CONFLICT`):

| `targetStatus` | Required stored / verified evidence | State changes applied on success (in addition to common fields below) |
|---|---|---|
| `COMPLETED` | `transferTransactionId` non-blank (stored on mint). | Sets `completedAt = now` if null and `restrictionEndDate = LocalDate.now(clock) + 45 days` (`AppConstants.RESTRICTION_DAYS`) if null, then transitions to `COMPLETED`. |
| `MINT_CONFIRMED` | `mintTransactionId` non-blank on mint **and** `verifiedTokens` (`request.tokensMinted()` if non-null else stored `mint.tokensMinted`) passes `isExactApprovedTokenAmount`: non-null, `signum() > 0`, scales cleanly to 8 decimals (`setScale(8, UNNECESSARY)`), and `compareTo(tokensAmount) == 0`. On HTTP DTO, supplied `tokensMinted` must also satisfy `@Positive` and `@Digits(integer = 11, fraction = 8)` (`400` if bean validation fails). This is what resolves `MINTED_AMOUNT_UNVERIFIED` after ledger verification (stored `tokensMinted` is null in that hold, so operator supplies `tokensMinted` matching approved `tokensAmount`). | Sets `tokensMinted = verifiedTokens.setScale(8, UNNECESSARY)`, then transitions to `MINT_CONFIRMED`. (If this moves it to `MINT_CONFIRMED`, a subsequent `/execute` call is still required to run the transfer leg.) |
| `PAYMENT_CONFIRMED` | Stored `providerReceipt` non-blank, stored `paidAmountKes` non-null and `paidAmountKes.compareTo(amountKes) == 0`, and stored `paymentReference` non-blank. Reconcile **never sets `providerReceipt` itself** and does not accept payment evidence fields other than `reason`/`targetStatus`. | Transitions to `PAYMENT_CONFIRMED` without mutating payment columns (after `PAYMENT_CONFIRMED` the mint still needs `approve()` before execution). |
| `PAYMENT_PENDING` | Reopens **only** when `statusBeforeReconciliation == PAYMENT_PENDING` (read before clearing) **and** `mintTransactionId == null` (no chain mint transaction ID recorded on the mint). Intended for reopening a payment-window reconciliation without chain execution. | Clears `paidAmountKes = null` and `paidAt = null` and refreshes `paymentExpiresAt = now + mintProperties.paymentWindow()` (default 24h), then transitions to `PAYMENT_PENDING`. (Code does not clear `providerReceipt` here.) |
| `FAILED` | Mandatory non-blank `reason` (checked above); no extra chain/payment evidence needed. | Transitions to terminal `FAILED` (sets `failureReason = null` per common clearing logic below). |

3. Common side effects on any successful reconcile: sets `reconciledBy = adminId`, `reconciledAt = now(clock)`, clears `statusBeforeReconciliation = null` and `failureReason = null` (target-specific `completedAt`/`restrictionEndDate`/`tokensMinted`/payment window updates above then apply in code order — note `PAYMENT_PENDING`/`MINT_CONFIRMED`/`COMPLETED` assignments occur after `failureReason = null`), transitions status via `stateMachine`, writes audit `MINT_RECONCILED` (with `reason` and `metadata_json` containing `targetStatus` and `priorFailureReason`), and enqueues customer `MINT_STATUS_CHANGED` outbox email (`"Your mint request has been reviewed by our operations team. Current status: <TARGET>"`, dedupe `mint-reconciled:{auditEvent.id}`).
   - Reconcile never synthesizes or overwrites `approverId`, `approvedAt`, `executorId`, `mintTransactionId`, `transferTransactionId`, or `providerReceipt`, and never calls `AdminMintService` directly. Late chain confirmations observed later can record missing transaction IDs via `applyConfirmation`, as described above.

Full `MintStateMachine` transition allowlist (`canTransition`/`validate`; command guards narrow this further):

| From `MintStatus` | Allowed target statuses in `MintStateMachine` | Command guards on top of state machine |
|---|---|---|
| `REQUESTED` | `PAYMENT_PENDING`, `REJECTED`, `FAILED` | API saves in `REQUESTED` and immediately transitions to `PAYMENT_PENDING` in the same TX; `REJECTED` allowed by `reject()` (though API-created rows commit in `PAYMENT_PENDING`); `FAILED` only by `stateMachine` allowlist (no public endpoint targets `FAILED` from `REQUESTED` — payment scheduler only expires `PAYMENT_PENDING`). |
| `PAYMENT_PENDING` | `PAYMENT_CONFIRMED`, `REJECTED`, `FAILED`, `RECONCILIATION_REQUIRED` | Payment confirm (match or mismatch hold), reject, payment scheduler expiry to `FAILED` (`PAYMENT_WINDOW_EXPIRED`). |
| `PAYMENT_CONFIRMED` | `APPROVED`, `REJECTED`, `RECONCILIATION_REQUIRED` | Approve requires non-blank receipt + verified wallet; reject; state machine allows hold (payment mismatch flows only run from `PAYMENT_PENDING` or duplicate-receipt branch). |
| `APPROVED` | `MINT_SUBMITTED`, `RECONCILIATION_REQUIRED` | Execute claim to `MINT_SUBMITTED` after four-eyes, approver/receipt hard-stops and wallet check; cannot reject after approval; no reconcile path targets `APPROVED`. |
| `MINT_SUBMITTED` | `MINT_CONFIRMED`, `RECONCILIATION_REQUIRED` | Chain confirmation with explicit confirmed status, explicit txId, and matching reported amount -> `MINT_CONFIRMED`; missing amount, mismatched amount, 4xx/operation failure, or unknown/pending timeout -> `RECONCILIATION_REQUIRED`. |
| `MINT_CONFIRMED` | `TRANSFER_SUBMITTED`, `RECONCILIATION_REQUIRED` | Execute transfer leg after `tokensMinted == tokensAmount` check, four-eyes, and wallet check. |
| `TRANSFER_SUBMITTED` | `COMPLETED`, `RECONCILIATION_REQUIRED` | Transfer confirmation with explicit confirmed status and explicit txId; failure/timeout paths go to `RECONCILIATION_REQUIRED`. |
| `RECONCILIATION_REQUIRED` | `PAYMENT_PENDING`, `PAYMENT_CONFIRMED`, `MINT_CONFIRMED`, `COMPLETED`, `FAILED` | Only `POST /{mintId}/reconcile` (`ADMIN`) with reason, version check, and per-target evidence guards; self-target, `APPROVED`, `MINT_SUBMITTED`, `TRANSFER_SUBMITTED`, and `REJECTED` are not in the allowlist. |
| `COMPLETED` | (none — terminal) | Terminal; `/execute` on `COMPLETED` returns current state without HTTP. |
| `REJECTED` | (none — terminal) | Terminal; no reconcile target back to any active status. |
| `FAILED` | (none — terminal) | Terminal; no outgoing transitions. |

### Admin user endpoint

`AdminUserController` base `/api/admin/users` — protected both by URL-level `/api/admin/users/**` `hasRole("ADMIN")` and method `@PreAuthorize("hasRole('ADMIN')")`:

| Method and path | Body | Success | Behavior and errors |
|---|---|---|---|
| `PATCH /api/admin/users/{userId}/enabled` | JSON `AdminUserEnabledRequest` `{enabled: Boolean (@NotNull)}` | `200 OK` `AdminUserEnabledResponse` `{userId, enabled}` | Calls `AuthService.setUserEnabled(userId, enabled)` in one transaction: sets `users.enabled`, increments `users.token_version` by 1 (invalidating all existing access JWTs immediately via `ver` check), and **only when disabling** (`enabled=false`) also sets `revoked_at` on all unreclaimed user refresh tokens (`revokeAllByUserId`). Re-enabling does not un-revoke prior refresh tokens — user logs in again. Errors: `400` validation, `401`/`403` (non-`ADMIN` role gets `403`), `404` user not found. Requires CSRF. |

### Newsletter endpoint

`NewsletterController` base `/api/newsletter`:

| Method and path | Auth / CSRF | Body | Success | Errors and behavior |
|---|---|---|---|---|
| `POST /api/newsletter/subscribe` | Public (`permitAll`), CSRF exempt | JSON `NewsletterSubscriptionRequest` `{email: string (@NotBlank @Email)}` | `200 OK` with **empty body** (`ResponseEntity<Void>`) | `NewsletterService` normalizes `email.trim().toLowerCase(Locale.ROOT)` and inserts into `newsletter_subscribers` (`@PrePersist` sets `subscribedAt`). Duplicate email -> `409` `CONFLICT` (also unique index `uk_newsletter_subscribers_email`); invalid format -> `400` `VALIDATION_FAILED`. Logs only `"Newsletter subscription created"` or `"Duplicate newsletter subscription attempt"` — **no email/PII in logs**. |

### Actuator OpenAPI and Swagger

| Method and path | Access rule | Notes |
|---|---|---|
| `GET /actuator/health`, `GET /actuator/health/**` (including `/actuator/health/liveness` and `/actuator/health/readiness` with `management.endpoint.health.probes.enabled: true`), `GET /actuator/info` | `permitAll` (public) | Exposed endpoints are restricted by `management.endpoints.web.exposure.include: health,info,metrics,prometheus`. `management.health.mail.enabled: false` disables the mail health indicator, so an async outbox SMTP outage does not turn `/actuator/health` (or its probes) DOWN; DB and other non-mail health indicators still run. Container `HEALTHCHECK` uses `/actuator/health`. |
| All other `/actuator/**` paths, including `GET /actuator/metrics`, `GET /actuator/metrics/{name}`, `GET /actuator/prometheus` | `hasRole('ADMIN')` (`ADMIN` JWT access token via Bearer header or `accessToken` cookie) | `micrometer-registry-prometheus` is a runtime dependency in `pom.xml`. Non-admin callers receive `403` (authenticated) or `401` (unauthenticated); CSRF applies to non-safe actuator methods. |
| `GET /v3/api-docs`, `GET /v3/api-docs/**`, `GET /swagger-ui/**`, `GET /swagger-ui.html`, `GET /webjars/**`, `GET /favicon.ico` | `permitAll` (public) | Springdoc OpenAPI `3.2.0`. `OpenApiConfig` title `NHX Kesy Platform API`, version `2.0`. Declares security schemes `bearerAuth` (HTTP bearer JWT), `sessionCookie` (API key in cookie `accessToken`), and `csrfToken` (API key in header `X-XSRF-TOKEN`); global security requirement lists `bearerAuth` and `sessionCookie`. |

### Removed legacy endpoints

The endpoints below have **no controller mappings** in the current codebase. Requests to them are not part of the API (an authenticated caller reaching DispatcherServlet gets `404` `RESOURCE_NOT_FOUND`; unauthenticated callers to non-permitAll paths get `401` from the security entry point first, or `403` if CSRF fails on non-exempt POST/PATCH requests).

| Removed endpoint | Replacement / current way |
|---|---|
| `POST /api/wallet/add` | `POST /api/wallet/challenge` then `POST /api/wallet/verify` (proof-of-ownership required) |
| `POST /api/admin/mint` | User `POST /api/kesy/mint` -> payment confirmation -> `POST /api/admin/mints/{mintId}/approve` -> `POST /api/admin/mints/{mintId}/execute` (SDK itself still receives downstream `POST /api/mint` on the SDK host) |
| `POST /api/admin/transfer` | Driven by `POST /api/admin/mints/{mintId}/execute` after `MINT_CONFIRMED` (SDK itself receives downstream `POST /api/token/transfer` on the SDK host) |
| `PATCH /api/admin/mints/{id}/status` (generic status overwrite) | Explicit transitions only: `/approve`, `/reject`, `/execute`, `/reconcile` |
| `POST /api/auth/refresh-token` | `POST /api/auth/refresh` (refresh cookie + CSRF) |
| `POST /api/user/kyc/submit` | `POST /api/kyc/submit` (multipart) |
| `GET` or `POST /api/user/profile` | `GET` or `POST /api/user` (and `POST /api/user/details` for legacy details subset) |

---

## Error contract and trace IDs

`GlobalExceptionHandler` (`@RestControllerAdvice`) handles exceptions raised inside DispatcherServlet (controller methods, bean/method validation, body conversion, upload limits, SQL/JPA translation, and `@PreAuthorize` method-security denials) and returns `application/problem+json`. `ProblemDetailWriter` builds every problem body:

- `type`: `"urn:nhx:problem:" + code.toLowerCase()` with `_` replaced by `-` (e.g. `CONCURRENT_MODIFICATION` -> `urn:nhx:problem:concurrent-modification`).
- `title`: HTTP reason phrase by default (custom titles in handler such as `"Validation failed"`, `"Concurrent update"`, `"Invalid parameter"`).
- `status`: numeric HTTP status; `detail`: safe human message; `instance`: `request.getRequestURI()` (path only — query strings such as SAS parameters are never copied into `instance`).
- Custom properties: `code` (stable string), `traceId` (MDC `traceId` or generated fallback), `timestamp` (UTC ISO-8601 `Instant`), and optional `errors` array for validation failures containing only `{field, code, message}` — **`rejectedValue` is never included**, so passwords, OTPs, and document numbers are not echoed in error bodies.

Example validation response:

```http
HTTP/1.1 400 Bad Request
Content-Type: application/problem+json
X-Trace-Id: 4f8c2d1a9b3e4c5d8a0f1e2d3c4b5a69
```

```json
{
  "type": "urn:nhx:problem:validation-failed",
  "title": "Validation failed",
  "status": 400,
  "detail": "One or more fields have validation errors",
  "instance": "/api/kesy/mint",
  "code": "VALIDATION_FAILED",
  "traceId": "4f8c2d1a9b3e4c5d8a0f1e2d3c4b5a69",
  "timestamp": "2026-12-29T10:15:30.123Z",
  "errors": [
    {
      "field": "amountKes",
      "code": "DecimalMin",
      "message": "Minimum mint amount is 1000000 KES"
    }
  ]
}
```

Filter-chain security errors (before DispatcherServlet: `AuthenticationEntryPoint` 401, `AccessDeniedHandler` 403, CSRF failure 403 `CSRF_TOKEN_INVALID`) also call `ProblemDetailWriter.write` and return the same `application/problem+json` structure with `code`, `traceId`, `timestamp`, and `X-Trace-Id` header — they do not pass through `@ControllerAdvice`.

**Trace correlation (`TraceIdFilter`):**

- Runs at `@Order(Ordered.HIGHEST_PRECEDENCE + 10)` on every request. If incoming `X-Trace-Id` matches `^[A-Za-z0-9-]{16,64}$` it is reused; otherwise a fresh 32-hex-char UUID (no hyphens) is generated.
- Stores the value in SLF4J `MDC` under key `traceId` (removed in `finally`), sets response header `X-Trace-Id`, and `logging.pattern.level` in `application.yml` is `"%5p [traceId=%X{traceId:-}]"` so log lines include `[traceId=...]`. Audit rows in both `mint_audit_events` and `kyc_audit_events` also persist MDC `trace_id` (max 64 chars).

**Exception-to-status/code mapping highlights:**

| HTTP status | `code` value(s) | Trigger in code |
|---|---|---|
| `400` | `VALIDATION_FAILED` | `MethodArgumentNotValidException`, `BindException`, `ConstraintViolationException`, `HandlerMethodValidationException` (first two populate `errors[]`; parameter constraint violations also populate `errors[]`), or `ValidationException` |
| `400` | `BAD_REQUEST` | `BadRequestException` (e.g. invalid side value, missing rejection reason when thrown as BadRequest, malformed webhook JSON, blank receipt) |
| `400` | `INVALID_DOCUMENT` | `InvalidDocumentException` from `KycDocumentValidator` (spoofed magic/MIME/extension, size, dimensions, duplicate front/back hashes, scanner rejection) |
| `400` | `INVALID_MINT_AMOUNT` | `InvalidMintAmountException` from `MintConventions` (decimals/precision/minimum amount) |
| `400` | `MISSING_REQUEST_PART` / `MISSING_PARAMETER` | Missing `@RequestPart("data")` or `documentFront` / missing required `@RequestParam` |
| `400` | `MALFORMED_REQUEST` / `MALFORMED_MULTIPART` / `INVALID_ARGUMENT` | Unreadable JSON body, wrong enum string in JSON (`HttpMessageNotReadableException`), type mismatch on param (e.g. non-UUID path variable), bad multipart, or `IllegalArgumentException` |
| `400` | `MISSING_REQUIRED_FIELD` | SQLState `23502` (`NOT NULL` violation) via `DataIntegrityViolationException` |
| `401` | `UNAUTHORIZED` | Security `AuthenticationEntryPoint` (missing/invalid/expired/revoked token on protected route, filter cleared context), `UnauthorizedException` (bad OTP, bad refresh token, bad webhook HMAC), or `AuthenticationException` inside MVC |
| `403` | `CSRF_TOKEN_INVALID` | Security `AccessDeniedHandler` when exception is `CsrfException` (missing/invalid CSRF header or cookie) |
| `403` | `FORBIDDEN` | Filter-chain access denied (URL rule, including non-admin `/actuator/**`), `@PreAuthorize` `AccessDeniedException` from method security (handled by `GlobalExceptionHandler` with generic detail), or `ForbiddenException` (e.g. four-eyes approver==executor, self-KYC review, wrong challenge owner, invalid wallet signature) |
| `403` | `KYC_NOT_VERIFIED` / `WALLET_NOT_VERIFIED` / `WALLET_MISMATCH` | `KycNotVerifiedException` (mint without verified KYC or wallet challenge without verified KYC), `WalletNotVerifiedException` (non-`ACTIVE`/unverified wallet), `WalletMismatchException` (wallet owner/network mismatch or on-chain account key mismatch) |
| `403` | `ACCOUNT_DISABLED` / `EMAIL_NOT_VERIFIED` | `AccountDisabledException` (`login` `DisabledException` catch, disabled account on OTP initiation/verification/refresh) or `EmailNotVerifiedException` |
| `404` | `RESOURCE_NOT_FOUND` | `NoResourceFoundException` (unknown route) and `ResourceNotFoundException` (entity/wallet/mint/document/challenge not found or not owned) — both return identical safe detail (`"The requested resource was not found"` for unknown routes vs exception message for `ResourceNotFoundException`, which contains no internal paths) |
| `405` | `METHOD_NOT_ALLOWED` | HTTP method not supported on an existing mapped path |
| `409` | `CONFLICT` | `ConflictException` (duplicate signup email, KYC already verified / wrong KYC case state / stale submission, `expectedVersion` mismatch in mint/KYC checks, already-consumed challenge, duplicate newsletter email, idempotency key payload mismatch, receipt already confirmed with different receipt) |
| `409` | `MINT_INVALID_TRANSITION` | `InvalidMintStatusTransitionException` (explicit code override, e.g. approve not in `PAYMENT_CONFIRMED`, execute from disallowed state, reject in non-rejectable state, reconcile not from `RECONCILIATION_REQUIRED` or illegal target) |
| `409` | `CONCURRENT_MODIFICATION` | Spring `OptimisticLockingFailureException` or JPA `OptimisticLockException` (`@Version` races on `Mint`, `KycCase`, `Wallet`, `NotificationOutbox`) |
| `409` | `DUPLICATE_RESOURCE` / `FOREIGN_KEY_VIOLATION` / `DATA_INTEGRITY_VIOLATION` | `DataIntegrityViolationException` SQLState `23505` -> `DUPLICATE_RESOURCE`; `23503` -> `FOREIGN_KEY_VIOLATION` (also 409); any other non-23502 integrity SQLState -> `DATA_INTEGRITY_VIOLATION` (409). SQL messages and constraint values are never returned to clients. |
| `409` | `WALLET_ALREADY_WHITELISTED` | `WalletAlreadyWhitelistedException` (wallet `(address, network)` already bound to another user) |
| `413` | `PAYLOAD_TOO_LARGE` | `MaxUploadSizeExceededException` (multipart file or request over configured 10MB / 25MB limits); detail `"Uploaded file or request exceeds the maximum allowed size"` |
| `415` | `UNSUPPORTED_MEDIA_TYPE` | Unsupported `Content-Type` (e.g. JSON posted to a `multipart/form-data` endpoint) |
| `429` | `TOO_MANY_REQUESTS` | `TooManyRequestsException` (explicit code; login IP / email+IP limit, public email flow IP limit, wallet hourly challenge limit, wallet failed signature attempts cap; also thrown inside `OtpService` before being caught silently by forgot/resend wrappers — note direct signup OTP cooldown/hourly cap surfaces as 429 and rolls back signup) |
| `500` / `503` | `INTERNAL_ERROR` (uncaught `Exception`), `INTERNAL_SERVER` (`InternalServerException`), `SERVICE_UNAVAILABLE` (`ServiceUnavailableException` — mirror node down, webhook secret unset, network failure to multisig), `STORAGE` (`StorageException` — storage write/open/URL failure) | All 5xx responses use **static generic `detail`**: `"An unexpected error occurred. Please try again later."` (for `BaseException` subclasses via `defaultDetail(status)` and uncaught exceptions). Exception messages, upstream SDK/mirror responses, blob URLs, and database errors are logged server-side (with class/exception details in server logs) but never returned in 5xx `detail`. Stack traces are logged server-side only and never serialized into problem bodies. |

Note on non-5xx `BaseException` `detail`: 4xx `BaseException` messages use `ex.getMessage()` — these messages are authored by the service code (e.g. `"Invalid or expired OTP"`, `"Minimum mint amount must be at least 1000000.00 KES"`) and do not include SQL or upstream bodies. Avoid putting raw downstream exception text into 4xx exception constructors.
