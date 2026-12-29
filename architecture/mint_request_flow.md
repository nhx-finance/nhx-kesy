# Mint Request, Payment, Approval, Execution and Reconciliation Flow

## Overview

KESY minting is payment-gated and driven by persisted `mints` rows. Clients never supply a blockchain transaction destination or mint amount to admin execution endpoints. Amount, token quantity, and destination are read from the database and re-validated at every transition boundary. Manual reconciliation from `RECONCILIATION_REQUIRED` can only move to **five** evidence-guarded targets and cannot manufacture approval or `*_SUBMITTED` execution states.

- Controller entry points:
  - User request and status: `KesyController` (`/api/kesy`) -> `MintRequestService`
  - Admin workflow: `AdminMintController` (`/api/admin/mints`) -> `MintWorkflowService`, `MintExecutionService`, `PaymentConfirmationService`
  - Automated payment callback: `PaymentWebhookController` (`POST /api/webhooks/payments/mint`) -> `PaymentConfirmationService`
- URL security and method security both apply (`SecurityConfig`):
  - `/api/admin/mints/*/approve` and `/reject` -> `ADMIN` or `MINT_APPROVER` (and matching `@PreAuthorize`)
  - `/api/admin/mints/*/execute` -> `ADMIN` or `MINT_EXECUTOR` (and matching `@PreAuthorize`)
  - `/api/admin/mints/*/reconcile` and `/payments/confirm` -> `ADMIN` only (and `hasRole('ADMIN')` on method)
  - Remaining `/api/admin/mints` list/audit/attempts endpoints pass broad `/api/admin/**` URL rule (4 staff roles) and are narrowed by `@PreAuthorize("hasAnyRole('ADMIN','MINT_APPROVER','MINT_EXECUTOR')")`.
- Domain enums:
  - `MintStatus` (11 values): `REQUESTED`, `PAYMENT_PENDING`, `PAYMENT_CONFIRMED`, `APPROVED`, `MINT_SUBMITTED`, `MINT_CONFIRMED`, `TRANSFER_SUBMITTED`, `COMPLETED`, `REJECTED`, `FAILED`, `RECONCILIATION_REQUIRED`
  - `MintStep` (2 values): `MINT`, `TRANSFER`
  - `ExecutionAttemptStatus` (4 values): `IN_FLIGHT`, `SUCCEEDED`, `UNKNOWN`, `FAILED_FINAL`
  - `WalletStatus` (3 values): `PENDING_VERIFICATION`, `ACTIVE`, `REVOKED` (only `ACTIVE` with non-null `verified_at` passes `Wallet.isVerified()`)
- Persistence entities and tables (part of Flyway V1–V7 schema): `Mint` -> `mints`, `MintAuditEvent` -> `mint_audit_events` (append-only by PostgreSQL trigger `trg_mint_audit_immutable` and Hibernate `@Immutable`), `MintExecutionAttempt` -> `mint_execution_attempts` (`UNIQUE(mint_id, step)` constraint `uk_mint_attempt_step`), `NotificationOutbox` -> `notification_outbox`.

## Sequence diagram

```mermaid
sequenceDiagram
    autonumber
    participant C as User Client
    participant KC as KesyController
    participant MR as MintRequestService
    participant DB as PostgreSQL
    participant WH as PaymentWebhookController
    participant AM as AdminMintController
    participant PC as PaymentConfirmationService
    participant WF as MintWorkflowService
    participant EX as MintExecutionService
    participant ET as MintExecutionTransactions
    participant SDK as AdminMintService
    participant TokenSDK as External Token SDK HTTP API

    C->>KC: POST /api/kesy/mint (JWT cookie/Bearer, X-XSRF-TOKEN, Idempotency-Key?)
    KC->>MR: requestMintWithResult(userId, MintRequest, key)
    MR->>DB: Lock user row PESSIMISTIC_WRITE; verify enabled + KYC VERIFIED; scale amount >= min; verify wallet ACTIVE/verified/network
    MR->>DB: Lookup (user_id, client_idempotency_key)
    alt Key exists with matching client_request_hash
        MR-->>KC: MintSubmissionResult(created=false, existing Mint)
        KC-->>C: HTTP 200 MintResponse(current status, transactionId=null)
    else Key exists with different hash
        MR-->>C: ConflictException -> HTTP 409 CONFLICT problem+json
    else New mint
        MR->>DB: Save Mint (REQUESTED -> PAYMENT_PENDING same TX, KESY-... payment_reference, tokens_amount, payment_expires_at), audit CREATED + PAYMENT_WINDOW_STARTED + outbox; commit
        KC-->>C: HTTP 201 MintResponse(PAYMENT_PENDING, paymentReference, paymentExpiresAt, transactionId=null)
    end

    alt HMAC payment provider webhook
        TokenSDK->>WH: POST /api/webhooks/payments/mint (X-Payment-Signature)
        WH->>WH: Secret non-blank (else 503), HMAC match (else 401); require paymentReference, providerReceipt, paidAmountKes non-blank/non-null (else 400 even if mintId given)
        WH->>PC: confirmProviderPaymentById (if mintId non-null) or confirmProviderPaymentByReference (else) — body paymentReference passed unchanged for byId
    else Manual payment confirmation (ADMIN at URL and method)
        AM->>PC: POST /{mintId}/payments/confirm -> confirmPayment(mintId, adminId, ConfirmMintPaymentRequest)
    end
    PC->>DB: Lock Mint PESSIMISTIC_WRITE; check replay match/conflict, receipt ownership, reference + amount match
    alt Exact match on PAYMENT_PENDING (or exact idempotent replay)
        PC->>DB: PAYMENT_CONFIRMED + provider_receipt + paid_amount_kes + paid_at + payment_provider + audit + outbox; commit
        PC-->>AM: 200 MintWorkflowResponse(PAYMENT_CONFIRMED)
    else Conflicting replay payload on already-recorded receipt
        PC-->>C: HTTP 409 CONFLICT (original payment untouched; TX rolled back)
    else Amount/reference mismatch or duplicate receipt on another mint
        PC->>DB: status_before_reconciliation + failure_reason, RECONCILIATION_REQUIRED (no provider_receipt set); commit
        PC-->>AM: HTTP 200 MintWorkflowResponse(RECONCILIATION_REQUIRED)
    end

    AM->>WF: POST /{mintId}/approve (optional ApproveMintRequest; roles ADMIN or MINT_APPROVER)
    WF->>DB: Lock Mint; check expectedVersion, PAYMENT_CONFIRMED, providerReceipt non-blank, verifyWallet; set approverId/approvedAt, APPROVED, audit, outbox; commit (NO SDK)

    AM->>EX: POST /{mintId}/execute (optional ExecuteMintRequest; roles ADMIN or MINT_EXECUTOR)
    EX->>ET: claimNextStep (TX 1)
    ET->>DB: Lock Mint, expectedVersion; four-eyes check FIRST (403); MINT hard-stops approverId/approvedAt/providerReceipt (409); verifyWallet; insert attempt IN_FLIGHT key=kesy-mint-{mintId}, status MINT_SUBMITTED, audit; commit
    EX->>SDK: mint(tokensAmount, idempotencyKey) — outside DB TX
    SDK->>TokenSDK: POST {sdk.url}/api/mint (Idempotency-Key, X-Request-ID, Bearer SDK key)
    TokenSDK-->>SDK: JSON body or HTTP/network outcome
    SDK-->>EX: response body or SdkDefinitiveRejectionException / SdkAmbiguousOutcomeException
    EX->>ET: recordHttpOutcome / recordDefinitiveRejection / recordUnknownOutcome (outcome TX)
    Note over ET,DB: MINT_CONFIRMED only on explicit CONFIRMED status + explicit chain txId field + reported amount == tokensAmount (tokensMinted from verified reportedAmount). Confirmed without amount -> record mintTransactionId + RECONCILIATION_REQUIRED MINTED_AMOUNT_UNVERIFIED (attempt UNKNOWN). Missing/unrecognized status or timeout -> attempt UNKNOWN, mint stays MINT_SUBMITTED (never FAILED).

    AM->>EX: POST /{mintId}/execute (second leg from MINT_CONFIRMED, executor != approver)
    EX->>ET: claimNextStep (TX 1: tokensMinted == tokensAmount check, verifyWallet, TRANSFER attempt kesy-transfer-{mintId}, status TRANSFER_SUBMITTED; commit)
    EX->>SDK: transfer(tokensAmount, DB wallet.walletAddress, key) — outside DB TX
    SDK->>TokenSDK: POST {sdk.url}/api/token/transfer {amount, targetAccountId}
    TokenSDK-->>SDK: response / error
    EX->>ET: recordHttpOutcome (outcome TX)
    ET->>DB: On explicit CONFIRMED status + explicit txId -> attempt SUCCEEDED, transfer_transaction_id, completed_at, restriction_end_date (+45 days), COMPLETED + audit + outbox; commit
    EX-->>AM: MintWorkflowResponse(COMPLETED)
    AM-->>C: HTTP 200 MintWorkflowResponse
```

## Mint lifecycle state diagram (`MintStateMachine`)

This is the exact transition allowlist in `MintStateMachine.TRANSITIONS`. Service commands apply additional guards on top of this graph, so an edge shown here may not have a public endpoint from every source state.

```mermaid
stateDiagram-v2
    [*] --> REQUESTED : created in TX
    REQUESTED --> PAYMENT_PENDING : same request TX commits here
    REQUESTED --> REJECTED : state machine allows (service reject allows; API commits PAYMENT_PENDING first)
    REQUESTED --> FAILED : state machine allows (no public endpoint from here)

    PAYMENT_PENDING --> PAYMENT_CONFIRMED : payment exact match (or guarded reconcile)
    PAYMENT_PENDING --> REJECTED : reject
    PAYMENT_PENDING --> FAILED : payment window expired (scheduler, when enabled)
    PAYMENT_PENDING --> RECONCILIATION_REQUIRED : payment mismatch or duplicate receipt

    PAYMENT_CONFIRMED --> APPROVED : approve (receipt + wallet recheck, four-eyes later)
    PAYMENT_CONFIRMED --> REJECTED : reject (refundRequired=true audit)
    PAYMENT_CONFIRMED --> RECONCILIATION_REQUIRED : state machine allowlist

    APPROVED --> MINT_SUBMITTED : execute MINT leg claim TX (four-eyes + metadata + wallet guards)
    APPROVED --> RECONCILIATION_REQUIRED : state machine allowlist (internal only)

    MINT_SUBMITTED --> MINT_CONFIRMED : explicit confirmed status + explicit txId + matching reported amount (or guarded reconcile to verified tokens)
    MINT_SUBMITTED --> RECONCILIATION_REQUIRED : missing/mismatched amount, 4xx, SDK failed status, unknown or PENDING timeout

    MINT_CONFIRMED --> TRANSFER_SUBMITTED : execute TRANSFER leg claim (tokensMinted == tokensAmount, wallet check)
    MINT_CONFIRMED --> RECONCILIATION_REQUIRED : state machine allowlist (flag path)

    TRANSFER_SUBMITTED --> COMPLETED : explicit confirmed status + explicit transfer txId (or guarded reconcile with transfer txId)
    TRANSFER_SUBMITTED --> RECONCILIATION_REQUIRED : 4xx, SDK failed status, unknown or PENDING timeout

    RECONCILIATION_REQUIRED --> PAYMENT_PENDING : ADMIN reconcile (statusBeforeReconciliation==PAYMENT_PENDING and no mintTransactionId)
    RECONCILIATION_REQUIRED --> PAYMENT_CONFIRMED : ADMIN reconcile (stored receipt + paidAmountKes==amountKes + reference)
    RECONCILIATION_REQUIRED --> MINT_CONFIRMED : ADMIN reconcile (mintTransactionId + verified tokensMinted == tokensAmount)
    RECONCILIATION_REQUIRED --> COMPLETED : ADMIN reconcile (transferTransactionId required)
    RECONCILIATION_REQUIRED --> FAILED : ADMIN reconcile (terminal, reason required)

    COMPLETED --> [*]
    REJECTED --> [*]
    FAILED --> [*]
```

Notes on `REQUESTED` and terminal states:

- `MintRequestService` saves the new row in `REQUESTED`, immediately calls `stateMachine.transition(..., PAYMENT_PENDING)`, and commits one transaction. Committed API mints therefore start at `PAYMENT_PENDING`; `REQUESTED` is recorded as `from_status` in the first `CREATED` audit event.
- `REJECTED`, `FAILED`, and `COMPLETED` have empty outgoing sets in `MintStateMachine` (`EnumSet.noneOf`).
- From `RECONCILIATION_REQUIRED`, `MintStateMachine` allows **exactly 5** targets (`PAYMENT_PENDING`, `PAYMENT_CONFIRMED`, `MINT_CONFIRMED`, `COMPLETED`, `FAILED`). It does **not** allow `APPROVED`, `MINT_SUBMITTED`, `TRANSFER_SUBMITTED`, `REJECTED`, or self-transition to `RECONCILIATION_REQUIRED`. `MintStateMachineTest.reconcileRequiredNeverTargetsItself` asserts `targets.size() == 5`.

## Phase 1 — Request mint (`MintRequestService`)

1. `KesyController.requestMint` (`@PreAuthorize("isAuthenticated()")`) passes `currentUser.getId()` from `UserPrincipal` (never from body), validated `MintRequest` (`amountKes`, `walletId`), and optional `Idempotency-Key` header to `requestMintWithResult` (returns `MintSubmissionResult`, `201` if `created()`, else `200`).
2. `Idempotency-Key` normalization requires `[A-Za-z0-9._:-]{1,128}` (after trim). Missing header stores null `client_idempotency_key` (no replay deduplication). Malformed key -> `400` `BAD_REQUEST`.
3. Pessimistic lock on `users` row (`entityManager.find(User.class, userId, PESSIMISTIC_WRITE)`) serializes concurrent requests by the same user. Requires `user.enabled` and `user.kycStatus == KycStatus.VERIFIED` else `403` `KYC_NOT_VERIFIED` (`KycNotVerifiedException`).
4. `MintConventions.validateAndScaleMintAmount`: scale 2 `UNNECESSARY`, strictly positive, <=17 integer digits, `>= mintProperties.minimumAmountKes()` (default `1,000,000.00`, mirrored by `@DecimalMin`); `tokensAmount = amountKes * kesToTokenRate()` (default `1`) scaled to 8 decimals `UNNECESSARY` with integer-digit limit check.
5. Wallet by `request.walletId` (`404` `RESOURCE_NOT_FOUND` if missing), then `MintConventions.verifyWallet(wallet, userId, mintProperties.network())` (owner match else `403` `WALLET_MISMATCH`; `status == ACTIVE` and `isVerified()` else `403` `WALLET_NOT_VERIFIED`; normalized network match with `app.mint.network` else `403` `WALLET_MISMATCH`; non-blank address).
6. Idempotency replay: `requestHash` = SHA-256 hex of `amountKesScaled2.toPlainString() + "|" + walletId`. Existing `(user_id, client_idempotency_key)` (unique partial index `uk_mints_user_client_idempotency`) with matching hash returns existing `Mint` (`200`, body has current status and `transactionId: null`); different hash -> `409` `CONFLICT`.
7. New row: `paymentReference = "KESY-" + 16 uppercase hex chars` (unique partial index `uk_mints_payment_reference`), `paymentExpiresAt = now + paymentWindow` (default `24h`), `tokensAmount`, `dateInitiated = LocalDate.now(clock)`, `REQUESTED -> PAYMENT_PENDING`, audits `CREATED` and `PAYMENT_WINDOW_STARTED`, outbox `MINT_STATUS_CHANGED` (`mint-created:{mintId}`) — all one transaction commit. `transactionId`/`treasuryTransactionId` remain null.

## Phase 2 — Payment confirmation (`PaymentConfirmationService`)

Both entry points require basic fields (`validateRequestBasics`): non-null `request`, non-blank `paymentReference` of length `<= 100`, non-blank `providerReceipt` of length `<= 100`, and non-null `paidAmountKes` — otherwise `BadRequestException` (`400` `BAD_REQUEST`, detail `"paymentReference, providerReceipt and paidAmountKes are required"`).

| Mode | Caller / role | DTO, lookup and routing | Actor metadata on successful match |
|---|---|---|---|
| Manual | `POST /api/admin/mints/{mintId}/payments/confirm` (URL `/api/admin/mints/*/payments/confirm` and method `ADMIN`, CSRF) | Path `mintId`; JSON `ConfirmMintPaymentRequest(paymentReference, providerReceipt, paidAmountKes, paidAt)`. Bean validation: `paymentReference` and `providerReceipt` `@NotBlank @Size(max=100)`, `paidAmountKes` `@NotNull @Digits(integer=17, fraction=2)`. | `actorId` = admin UUID, `actorType = "ADMIN"`, `paymentProvider = "MANUAL_VERIFIED"`, `payment_confirmed_by` = admin UUID |
| Webhook | `POST /api/webhooks/payments/mint` (`permitAll`, CSRF exempt, HMAC verified) | Raw body HMAC-SHA256 verified with `PAYMENT_WEBHOOK_SECRET` (blank secret `503`, bad signature `401`) before JSON parse (`400` on malformed JSON). `PaymentWebhookRequest(mintId, paymentReference, providerReceipt, paidAmountKes, paidAt)`: controller explicitly rejects null/blank `paymentReference` (`400` **even if `mintId` is non-null** — no fallback to `mint.paymentReference`), blank or >100-char `providerReceipt`, or null `paidAmountKes`. If `mintId != null` -> `confirmProviderPaymentById(mintId, confirm)` locks mint by ID and passes `confirm` (with body `paymentReference`) unchanged to `doConfirm`; else `confirmProviderPaymentByReference(paymentReference.trim(), ...)` finds mint by reference (`404` if unknown), locks it, and builds `effective` with that reference. | `actorId` = null (`payment_confirmed_by` null), `actorType = "PAYMENT_PROVIDER"`, `paymentProvider = "MPESA"` |

Inside `doConfirm` (under `findByIdForUpdate` mint row lock, `@Transactional` on public entry methods):

1. **Same-receipt idempotent replay with strict payload match:** if `receipt.equals(mint.getProviderReceipt())` and `mint.getStatus()` is neither `PAYMENT_PENDING` nor `RECONCILIATION_REQUIRED`:
   - Compute `validPaidAmount = MintConventions.scaleKesOrNull(request.paidAmountKes())` (null if negative, >2 decimals, or >17 integer digits).
   - `amountMatchesReplay` = `validPaidAmount != null && mint.getPaidAmountKes() != null && validPaidAmount.compareTo(mint.getPaidAmountKes()) == 0`.
   - Reference replay match: stored trimmed reference `equalsIgnoreCase` trimmed request reference.
   - **If both match:** return `mint` unchanged (HTTP 200, no new audit or outbox row, original `paidAt` kept).
   - **If either differs:** throw `ConflictException` (`409` `CONFLICT`, `"Conflicting replay payload for an already-recorded provider receipt"`) — outer `@Transactional` rolls back and the original confirmed payment columns and status remain completely unchanged.
2. **Duplicate receipt on another mint** (`findByProviderReceipt(receipt)` returns different `other` mint):
   - Current mint already `RECONCILIATION_REQUIRED` -> return `mint` unchanged (`200`).
   - Current mint in `PAYMENT_ALREADY_CONFIRMED_STATUSES` (`PAYMENT_CONFIRMED`, `APPROVED`, `MINT_SUBMITTED`, `MINT_CONFIRMED`, `TRANSFER_SUBMITTED`, `COMPLETED`) -> `409` `CONFLICT` (rolls back).
   - Otherwise (typically `PAYMENT_PENDING`) -> set `statusBeforeReconciliation = priorStatus`, `paidAmountKes = validPaidAmount`, `failureReason = "DUPLICATE_PROVIDER_RECEIPT"`, transition to `RECONCILIATION_REQUIRED`, audit `PAYMENT_DUPLICATE_RECEIPT` with `conflictingMintId` and amounts metadata, **do not set `provider_receipt` on loser**, return HTTP 200 with body `RECONCILIATION_REQUIRED`. DB partial unique `uk_mints_provider_receipt` also prevents two non-null stored receipts from duplicating.
3. **Already confirmed with different receipt:** if status in `PAYMENT_ALREADY_CONFIRMED_STATUSES` -> `409` `CONFLICT`.
4. **Source state check:** only `PAYMENT_PENDING` continues; any other status -> `InvalidMintStatusTransitionException` (`409` `MINT_INVALID_TRANSITION`).
5. **Exact reference/amount check:** `referenceMatches` = stored trimmed reference non-empty and `equalsIgnoreCase(receivedTrimmed)`; `amountMatches` = `validPaidAmount != null && validPaidAmount.compareTo(mint.getAmountKes()) == 0`.
   - Match: set `providerReceipt`, `paidAmountKes`, `paidAt` (request or now), `paymentConfirmedBy`, `paymentProvider`, clear `failureReason`, transition to `PAYMENT_CONFIRMED`, audit `PAYMENT_CONFIRMED`, enqueue `MINT_STATUS_CHANGED` email (`mint-payment-confirmed:{mintId}`).
   - Mismatch: set `statusBeforeReconciliation = PAYMENT_PENDING`, `paidAmountKes = validPaidAmount` (or null), `failureReason = PAYMENT_REFERENCE_MISMATCH` (if `!referenceMatches`) else `PAYMENT_AMOUNT_MISMATCH`, transition to `RECONCILIATION_REQUIRED`, audit `PAYMENT_CONFIRMATION_MISMATCH` with metadata `providerReceipt`, `paidAmountKes`, `expectedAmountKes`, `receivedReference`, `expectedReference`. Does **not** set `provider_receipt` column on the mint and never credits payment. Returns **HTTP 200** `MintWorkflowResponse` with `status = RECONCILIATION_REQUIRED` (handled reconciliation observation, not a transport/auth error).

## Phase 3 — Approval and rejection (`MintWorkflowService`)

- **Approve** (`POST /api/admin/mints/{mintId}/approve`, URL and method roles `ADMIN`, `MINT_APPROVER`):
  - Locks mint (`findByIdForUpdate`), checks `expectedVersion` (`409` `CONFLICT` on mismatch).
  - Requires `PAYMENT_CONFIRMED` (`409` `MINT_INVALID_TRANSITION` otherwise) and non-blank `providerReceipt` (`409` `MINT_INVALID_TRANSITION` otherwise).
  - `MintConventions.verifyWallet` rechecked (`403` `WALLET_NOT_VERIFIED` / `WALLET_MISMATCH`).
  - Sets `approverId` from `UserPrincipal` and `approvedAt` from `Clock`, transitions to `APPROVED`, audits `MINT_APPROVED` (`reason` = `request.notes()` truncated to 1000 chars, internal only, metadata `approverId`), queues `MINT_STATUS_CHANGED` email with fixed safe text. **Never calls SDK.**
- **Reject** (`POST /api/admin/mints/{mintId}/reject`, URL and method roles `ADMIN`, `MINT_APPROVER`):
  - `REJECTABLE_STATUSES` = `{REQUESTED, PAYMENT_PENDING, PAYMENT_CONFIRMED}` only (`409` `MINT_INVALID_TRANSITION` otherwise).
  - `reason` required non-blank `<=500` chars (service checks blank -> `400` `BAD_REQUEST`; bean `@NotBlank @Size(max=500)` -> `400` `VALIDATION_FAILED`).
  - Sets `rejectionReason`, terminal `REJECTED`, audits `MINT_REJECTED` with `refundRequired = (fromStatus == PAYMENT_CONFIRMED)` metadata, emails customer-safe reason (refund itself remains external finance work).

## Phase 4 — Execution (`MintExecutionService` and `MintExecutionTransactions`)

### Three-transaction boundary and claim hard-stops

`MintExecutionService.execute(mintId, executorId, expectedVersion)` is not annotated `@Transactional`. It delegates to transactional methods on `MintExecutionTransactions`:

1. **TX 1 — `claimNextStep(mintId, executorId, expectedVersion, requireActor=true)` (commits before HTTP)** under locked `Mint` (`findByIdForUpdate`), in exact order:
   - `MintWorkflowService.checkExpectedVersion(mint, expectedVersion)` (`409` `CONFLICT` on mismatch).
   - Early returns:
     - `COMPLETED` -> `ClaimResult(false, null, currentState)` (`200` current state, no SDK).
     - `MINT_SUBMITTED` or `TRANSFER_SUBMITTED` -> if `requireActor` and (`executorId == null || executorId.equals(mint.getApproverId())`) throw `ForbiddenException` (`403`); otherwise return current state (`shouldExecute=false`, no second POST).
   - Determine step and transfer amount pre-check:
     - `APPROVED` -> `MintStep.MINT`
     - `MINT_CONFIRMED` -> if `tokensMinted == null || tokensMinted.compareTo(tokensAmount) != 0`, call `flagReconciliation(mint, "MINTED_AMOUNT_MISMATCH", executorId, "ADMIN", ...)` (commits in this TX, mint -> `RECONCILIATION_REQUIRED`) and return `ClaimResult(false, null, currentState)` (HTTP 200 body now `RECONCILIATION_REQUIRED`, no SDK). Else `MintStep.TRANSFER`.
     - Other status -> `InvalidMintStatusTransitionException` (`409` `MINT_INVALID_TRANSITION`, `"Cannot execute mint in status ..."`).
   - **Four-eyes check (before MINT metadata hard-stops):** `(requireActor && executorId == null) || (executorId != null && executorId.equals(mint.getApproverId()))` -> `ForbiddenException` (`403` `FORBIDDEN`, `"Approver and executor must be different principals"`). Self-execution by approver always yields **403** here even if approval metadata or receipt is missing. Note check binds executor to `approverId` (not `mint.executorId` from a prior leg).
   - **MINT hard-stops (`step == MintStep.MINT`):**
     - `approverId == null || approvedAt == null` -> `ConflictException` (`409` `CONFLICT`, `"Approved mint is missing approver identity or approval timestamp"`).
     - `providerReceipt == null || providerReceipt.isBlank()` -> `ConflictException` (`409` `CONFLICT`, `"Cannot execute mint without a confirmed payment receipt"`).
   - `MintConventions.verifyWallet` (`403` wallet mismatch/not verified).
   - Existing `attemptRepository.findByMintIdAndStep(mintId, step)` present -> return current state `shouldExecute=false` (and DB `uk_mint_attempt_step` prevents duplicate insert).
   - Build and insert `MintExecutionAttempt`: `idempotencyKey = "kesy-mint-" + mintId` or `"kesy-transfer-" + mintId`; `requestHash = sha256(step + "|" + formatAmount(tokensAmount) + "|" + (destination or "") + "|" + key)`; `status = IN_FLIGHT`, `attemptCount = 1`, `startedAt = now`, `nextPollAt = now + sdk.readTimeout + 5s`. Set `mint.executorId` on MINT leg and `executionStartedAt` if null, transition to `MINT_SUBMITTED` or `TRANSFER_SUBMITTED`, audit with `attemptId` and key/hash/amount/step/destination metadata, commit.
2. **HTTP outside transaction (`AdminMintService`):**
   - MINT: `POST {sdk.url}/api/mint` with `AdminMintRequest` serialized as `{"amount": "<tokensAmount stripped>"}`.
   - TRANSFER: `POST {sdk.url}/api/token/transfer` with `AdminTransferRequest` serialized via `@JsonProperty` as `{"amount": "...", "targetAccountId": "<DB walletAddress>"}`.
   - Headers: `Content-Type: application/json`, `Origin: <sdk.url>`, `Authorization: Bearer <sdk-api-key>`, `Idempotency-Key: <key>`, `X-Request-ID: <key>`. Timeouts from `RestClientConfig` (`sdk.connect-timeout` 5s, `sdk.read-timeout` 20s defaults). No Resilience4j retries on money-moving POSTs; `AdminMintService` never generates keys internally.
   - HTTP 4xx -> `SdkDefinitiveRejectionException`; 5xx / `ResourceAccessException` / other `RestClientException` -> `SdkAmbiguousOutcomeException` (or `MintExecutionService` catches raw `RestClientException` -> `recordUnknownOutcome(..., "SDK_CLIENT_ERROR")`).
3. **Outcome TX (short transactions via Spring proxy on `MintExecutionTransactions`):**
   - `recordDefinitiveRejection`: locks `Mint` then attempt via `lockPair` (probe lookup then mint lock then `findByIdForUpdate` attempt lock — consistent lock order). If attempt `SUCCEEDED` return unchanged; else attempt `FAILED_FINAL`, `lastError = SDK_REJECTED_HTTP_<status>`, `nextPollAt = null`, `lastPolledAt = now`, and if mint in `*_SUBMITTED` set `statusBeforeReconciliation`, `failureReason` same, transition to `RECONCILIATION_REQUIRED`, audit `EXECUTION_DEFINITIVE_REJECTED`. Never sets mint `FAILED`.
   - `recordDownstreamFailure` / internal body-failed path: same attempt `FAILED_FINAL` pattern and mint `RECONCILIATION_REQUIRED` with `SDK_OPERATION_<statusLabel>` and audit `EXECUTION_DOWNSTREAM_FAILED`.
   - `recordUnknownOutcome` / `recordUnknownInternal`: if attempt already `SUCCEEDED` no-op; else attempt `status = UNKNOWN`, `lastError` truncated to 200 safe code/message, `lastPolledAt` and `nextPollAt` (`backoff` 15–120s) updated; **mint status stays `*_SUBMITTED`**; audit `EXECUTION_OUTCOME_UNKNOWN` (`fromStatus == toStatus` current mint status).

### Fail-closed confirmation rules and `tokensMinted` source

#### Explicit field contract

- `AdminMintService.extractTransactionId(root)` reads **only** `"transactionId"`, `"transaction_id"`, `"hash"`, `"txHash"`, `"transactionHash"` via `firstText` (first non-null non-blank string, trimmed). It **never** reads generic `"id"`.
- `AdminMintService.extractAmount(root)` (used by `getOperationStatus` on status GET) reads `"amount"`, `"tokenAmount"`, or `"tokensAmount"` (first non-blank) and parses `new BigDecimal(raw)` (NumberFormatException -> null).
- `MintExecutionTransactions.parseBody` (used on **POST** `recordHttpOutcome` responses) reads:
  - `status`: JSON field `"status"` only (`trim().toUpperCase(Locale.ROOT)`, blank -> null).
  - `txId`: `AdminMintService.extractTransactionId` (the 5 explicit fields above).
  - `amount`: JSON field `"amount"` only (`new BigDecimal`, NumberFormatException -> null). **POST body parsing does not read `tokenAmount`/`tokensAmount` aliases today** — only status-GET `extractAmount` does. Document and verify the actual SDK's POST response uses `amount`.

#### `recordHttpOutcome` exact branch order

1. `responseBody` null/blank -> `recordUnknownInternal` `"EMPTY_SDK_RESPONSE"` (attempt `UNKNOWN`, mint stays `*_SUBMITTED`).
2. `parseBody` not a JSON object (unparseable JSON or array/scalar root) -> `recordUnknownInternal` `"MALFORMED_SDK_RESPONSE"` (attempt `UNKNOWN`, mint stays `*_SUBMITTED`).
3. `parsed.status() != null && PENDING_STATES.contains(parsed.status())` (`PENDING`, `PROCESSING`, `SUBMITTED`, `ACCEPTED`, `IN_PROGRESS`, `QUEUED`):
   - Locks pair; if attempt already `SUCCEEDED` returns current mint unchanged.
   - Sets attempt `status = IN_FLIGHT`, `transactionId` = truncated `parsed.txId()` on **attempt row only** (if non-null), `responseBody` (max 2000), `lastError = null`, `lastPolledAt = now`, `nextPollAt = now + pollBackoffSeconds` (`min(120, 15 * min(max(attemptCount, 1), 8))`), `updatedAt = now`. Mint remains `*_SUBMITTED`; `mint.mintTransactionId` and `tokensMinted` are **not** set here.
4. `parsed.status() != null && FAILED_STATES.contains(parsed.status())` (`FAILED`, `REJECTED`, `CANCELLED`, `CANCELED`) -> `recordDownstreamFailureInternal(attemptId, "SDK_OPERATION_" + status, now)` (attempt `FAILED_FINAL`, mint `RECONCILIATION_REQUIRED`).
5. `parsed.txId() == null` -> `recordUnknownInternal(attemptId, "MISSING_TRANSACTION_ID", now)` (attempt `UNKNOWN`, mint stays `*_SUBMITTED`). Because this check comes **before** step 6/7, missing txId yields `MISSING_TRANSACTION_ID` even if `status` was missing or unrecognized (or `CONFIRMED` with no txId).
6. `parsed.status() != null && CONFIRMED_STATES.contains(parsed.status())` (`CONFIRMED`, `COMPLETED`, `SUCCESS`, `SUCCEEDED` — normalized uppercase) -> `applyConfirmation(attemptId, parsed.txId(), parsed.amount(), responseBody, now)`.
7. Otherwise (txId present, but status null/blank or unrecognized non-listed value) -> `recordUnknownInternal` with `"MISSING_SDK_STATUS"` when `parsed.status() == null` or `"UNRECOGNIZED_SDK_STATUS"` otherwise. Attempt becomes `UNKNOWN` with that `lastError`, mint **stays in `MINT_SUBMITTED` or `TRANSFER_SUBMITTED`** — never `FAILED`, never confirmed — and an `EXECUTION_OUTCOME_UNKNOWN` audit row is written.

#### `applyConfirmation` (reached from POST explicit confirmed branch or `recordChainConfirmation` from confirmed status-GET)

Common start: `lockPair` (lock `Mint` then `MintExecutionAttempt` row), `cleanTxId = MintConventions.truncate(txId.trim(), 128)`. (`recordChainConfirmation` rejects null/blank txId with `recordUnknownOutcome(..., "MISSING_TRANSACTION_ID")` before calling `applyConfirmation`.)

For `MintStep.MINT`:

1. **Idempotent already-confirmed:** `mint.getStatus() == MINT_CONFIRMED && cleanTxId.equals(mint.getMintTransactionId())` -> if attempt not `SUCCEEDED`, `markAttemptSucceeded`; return current mint unchanged.
2. **`MINT_SUBMITTED` with missing reported amount (`reportedAmount == null`) — `MINTED_AMOUNT_UNVERIFIED`:**
   - Records chain evidence: `mint.setMintTransactionId(cleanTxId)`.
   - Sets attempt `status = UNKNOWN` (NOT `SUCCEEDED`), `attempt.setTransactionId(cleanTxId)`, `responseBody` (truncated 2000), `lastError = "MINTED_AMOUNT_UNVERIFIED"`, `lastPolledAt = now`, `updatedAt = now` (`nextPollAt` is left unchanged in this branch. If the scheduler still polls that attempt because `status` remains `UNKNOWN` and `nextPollAt` is due, a further confirmed status result with a real txId goes through branch 4 — the late-confirmation branch — which marks the attempt `SUCCEEDED` and still leaves the mint in `RECONCILIATION_REQUIRED`.).
   - Calls `flagReconciliation(mint, "MINTED_AMOUNT_UNVERIFIED", null, "SYSTEM", detail)` which transitions mint to `RECONCILIATION_REQUIRED` (setting `statusBeforeReconciliation = MINT_SUBMITTED` and `failureReason = MINTED_AMOUNT_UNVERIFIED` because prior status was `MINT_SUBMITTED`) and writes `MINT_RECONCILIATION_FLAGGED` audit (`actorId` null, `actorType` `SYSTEM`, reason `detail`).
   - `tokensMinted` is left unset (null on new mint) — never fabricated from request amount.
3. **`MINT_SUBMITTED` with mismatched reported amount (`reportedAmount.compareTo(tokensAmount) != 0`):**
   - Attempt `status = UNKNOWN`, `lastError = "MINTED_AMOUNT_MISMATCH"`, `lastPolledAt = now`, `updatedAt = now` (this branch does not set `mint.mintTransactionId`).
   - `flagReconciliation(..., "MINTED_AMOUNT_MISMATCH", mint.getExecutorId(), "SYSTEM", ...)` transitions mint to `RECONCILIATION_REQUIRED` (`failureReason = MINTED_AMOUNT_MISMATCH`, `statusBeforeReconciliation = MINT_SUBMITTED`) and writes `MINT_RECONCILIATION_FLAGGED` audit.
4. **Late chain confirmation (`mint.getStatus() != MINT_SUBMITTED` after branch 1 — e.g. mint is `RECONCILIATION_REQUIRED`):**
   - Sets `mint.mintTransactionId` if currently null.
   - Calls `markAttemptSucceeded(attempt, cleanTxId, rawBody, now)` — attempt becomes **`SUCCEEDED`** (`transactionId`, `responseBody` truncated, `lastError = null`, `nextPollAt = null`).
   - If `reportedAmount != null && reportedAmount.compareTo(tokensAmount) == 0`: sets `mint.tokensMinted = reportedAmount.setScale(8, RoundingMode.UNNECESSARY)` (verified reported amount). Else if `mint.tokensMinted` is still null: sets `mint.failureReason = "MINTED_AMOUNT_UNVERIFIED"` (leaving the hold flagged for operator review).
   - If `!alreadySucceeded` (attempt wasn't already `SUCCEEDED`): writes `LATE_CHAIN_CONFIRMATION_OBSERVED` audit (`actorType` `SYSTEM`, reason `"Mint confirmed by chain while mint status was <currentStatus>"`, metadata `transactionId`).
   - **Mint status is not changed** — a mint in `RECONCILIATION_REQUIRED` stays in `RECONCILIATION_REQUIRED` for human decision (`/reconcile` required to advance it). Also sets `mint.setMintTransactionId` only if null so an earlier recorded txId is not overwritten here.
5. **Normal verified mint confirmation (`MINT_SUBMITTED` with non-null matching `reportedAmount`):**
   - `markAttemptSucceeded`, `mint.setMintTransactionId(cleanTxId)`, `mint.setTokensMinted(reportedAmount.setScale(8, RoundingMode.UNNECESSARY))` (from verified reported amount), `stateMachine.transition(mint, MINT_CONFIRMED)`, audit `MINT_CONFIRMED` (`SYSTEM`, actor metadata `mint.getExecutorId()` in `actorId` param of `auditService.record` with actorType `"SYSTEM"`), customer outbox email `MINT_STATUS_CHANGED` (`mint-confirmed:{mintId}`).

For `MintStep.TRANSFER`:

1. Already `COMPLETED` with same `transferTransactionId` -> ensure attempt `SUCCEEDED`, return unchanged.
2. Mint not `TRANSFER_SUBMITTED` (late confirmation branch): set `transferTransactionId` if null, mark attempt `SUCCEEDED`, if `!alreadySucceeded` audit `LATE_CHAIN_CONFIRMATION_OBSERVED`, leave mint status unchanged.
3. `TRANSFER_SUBMITTED`: mark attempt `SUCCEEDED`, set `transferTransactionId`, `completedAt = now`, `restrictionEndDate = LocalDate.now(clock).plusDays(AppConstants.RESTRICTION_DAYS)` (`45`), transition to `COMPLETED`, audit `MINT_COMPLETED` with `transactionId` and `restrictionEndDate` metadata, enqueue customer `MINT_STATUS_CHANGED` email (`mint-completed:{mintId}`).

### Outcome summary table

| Outcome (after transport/HTTP classification) | Attempt status | Mint status | Evidence and `last_error` / `failure_reason` |
|---|---|---|---|
| Explicit `CONFIRMED` set (`CONFIRMED`, `COMPLETED`, `SUCCESS`, `SUCCEEDED`) + explicit chain `txId` + MINT `amount` present and equal to `tokensAmount` | `SUCCEEDED` | `MINT_CONFIRMED` (or unchanged for idempotent replay) | `mintTransactionId` set, `tokensMinted = reportedAmount` scale 8. |
| Explicit `CONFIRMED` status + `txId`, MINT `amount` absent | `UNKNOWN` | `RECONCILIATION_REQUIRED` (from `MINT_SUBMITTED`) | `mint.mintTransactionId` recorded (and attempt txId set); `lastError` / `failureReason` = `MINTED_AMOUNT_UNVERIFIED`. Operator reconciles to `MINT_CONFIRMED` with verified `tokensMinted`. |
| MINT reported amount differs from `tokensAmount` on `MINT_SUBMITTED` | `UNKNOWN` | `RECONCILIATION_REQUIRED` | `lastError` and `failureReason` = `MINTED_AMOUNT_MISMATCH`. |
| Transfer pre-check in `claimNextStep` finds stored `tokensMinted` != `tokensAmount` (or null) on `MINT_CONFIRMED` | Existing attempt row untouched (no new attempt created) | `RECONCILIATION_REQUIRED` (committed in claim TX) | `failureReason = MINTED_AMOUNT_MISMATCH`; `flagReconciliation` audit written; HTTP call is skipped and controller gets HTTP 200 with hold status. |
| Late confirmed chain result (txId present, amount matching or not) while mint already held (`RECONCILIATION_REQUIRED`) | `SUCCEEDED` | Stays `RECONCILIATION_REQUIRED` (not auto-confirmed) | Records missing `mintTransactionId` if null; sets `tokensMinted` when reported amount matches; else sets `failureReason = MINTED_AMOUNT_UNVERIFIED` if `tokensMinted` null. Audit `LATE_CHAIN_CONFIRMATION_OBSERVED`. |
| Explicit `PENDING` set status | `IN_FLIGHT` (unless already `SUCCEEDED`) | Stays `*_SUBMITTED` | `lastError` null; optional txId stored on attempt row only; `nextPollAt` scheduled. |
| Explicit `FAILED` set status | `FAILED_FINAL` | `RECONCILIATION_REQUIRED` | `SDK_OPERATION_<status>` in attempt `lastError` and mint `failureReason`; audit `EXECUTION_DOWNSTREAM_FAILED`. |
| HTTP 4xx on POST | `FAILED_FINAL` | `RECONCILIATION_REQUIRED` (from `*_SUBMITTED`) | `SDK_REJECTED_HTTP_<status>`; audit `EXECUTION_DEFINITIVE_REJECTED`. Never `FAILED` directly. |
| Timeout/connection error/5xx/empty/non-JSON response | `UNKNOWN` | Stays `*_SUBMITTED` | Safe label in `lastError` (e.g. `EMPTY_SDK_RESPONSE`, `MALFORMED_SDK_RESPONSE`, or truncated error message); audit `EXECUTION_OUTCOME_UNKNOWN`. Never `FAILED` or confirmed. |
| Missing txId (any non-pending/non-failed body, or `recordChainConfirmation` null txId) | `UNKNOWN` | Stays `*_SUBMITTED` | `lastError = MISSING_TRANSACTION_ID` (checked before status-missing/unrecognized labels). |
| TxId present but `status` missing/blank | `UNKNOWN` | Stays `*_SUBMITTED` | `lastError = MISSING_SDK_STATUS`. Never confirmed or failed. |
| TxId present but unrecognized `status` text | `UNKNOWN` | Stays `*_SUBMITTED` | `lastError = UNRECOGNIZED_SDK_STATUS`. Never confirmed or failed. |

## Reconciliation, status polling and timeout rules

### Automatic reconciliation scheduler (`MintReconciliationScheduler`)

Conditional on `app.mint.reconciliation-enabled=true` (`havingValue="true", matchIfMissing=false`; `true` in `application-prod.yml`, `false` default in `application.yml`/`dev`/`test`). Fixed delay `app.mint.reconciliation-interval` (default `30s`). Each `reconcileBatch()` processes up to 50 due attempts (`IN_FLIGHT`/`UNKNOWN` with `nextPollAt <= now`, ordered `nextPollAt` ascending) and then up to 50 expired `PAYMENT_PENDING` payment windows.

Status lookup `AdminMintService.getOperationStatus(idempotencyKey)`:

- GET URL: `joinUrl(sdk.url, sdk.status-path.replace("{key}", UriUtils.encodePathSegment(key, UTF_8)))` (`/api/operations/{key}` default). Headers `Origin` and `Authorization: Bearer <sdk-api-key>`.
- HTTP 404 -> `SdkOperationStatus.notFoundStatus()` (`known=false, notFound=true, status="NOT_FOUND"`). Other 4xx -> `SdkDefinitiveRejectionException`; 5xx/network/other `RestClientException` -> `SdkAmbiguousOutcomeException`. Scheduler catches `RuntimeException` around `getOperationStatus` and calls `recordPollWithoutProgress(attemptId, true, true)` — status lookup transport/HTTP failures never directly fail or reject the mint, and timeout check still applies.
- Blank/non-JSON/non-object response body -> `SdkOperationStatus(known=false, notFound=false, status="UNKNOWN", ...)`, which is neither confirmed/pending/failed/notFound -> final branch `recordPollWithoutProgress(true, true)`.
- JSON object body -> `known=true, notFound=false`, `status` from `firstText(root, "status", "operationStatus", "state")` uppercased or `"UNKNOWN"` when absent (**no `CONFIRMED` inference from txId**), `txId` via 5-field `extractTransactionId`, `amount` via 3-field `extractAmount` (`amount`, `tokenAmount`, `tokensAmount`). `isConfirmed()`/`isPending()`/`isFailed()` require `known=true` and membership in `CONFIRMED_STATES` / `PENDING_STATES` / `FAILED_STATES` (same sets as `MintExecutionTransactions`).

`processAttempt` decision table:

| Lookup outcome | Method call and exact effect |
|---|---|
| `status == null` or exception thrown during `getOperationStatus` | `recordPollWithoutProgress(attemptId, true, true)` -> `markUnknown=true` sets attempt `UNKNOWN` if currently `IN_FLIGHT`, `checkTimeout=true` checks age against `unknown-outcome-timeout`. |
| `notFound()` and `sdk.idempotency-guaranteed=true` | Calls `prepareSafeRetry(attemptId)` (locks pair; checks attempt not `SUCCEEDED`, mint `*_SUBMITTED`, `nextPollAt` due; if age >= `unknown-outcome-timeout` calls `flagUnknownTimeout` with `EXECUTION_OUTCOME_UNKNOWN_TIMEOUT` and returns null). When returning work: increments `attemptCount`, sets `lastPolledAt`, and sets lease `nextPollAt = now + max(pollBackoffSeconds(attemptCount), sdk.readTimeout + 5s)` so another instance's `getDueAttemptSnapshots` will not consider this attempt due while the HTTP retry may still be in flight. Then `executeHttpRetry` re-POSTs with the **same persisted `idempotencyKey`**. If `prepareSafeRetry` returns null (and didn't itself flag timeout), scheduler runs `recordPollWithoutProgress(true, true)`. |
| `notFound()` and `sdk.idempotency-guaranteed=false` (default) | Never re-POSTs; `recordPollWithoutProgress(true, true)`. |
| `isConfirmed()` with non-blank `transactionId` | `recordChainConfirmation(attemptId, txId, status.amount(), status.rawBody())` -> `applyConfirmation` (including MINT `MINTED_AMOUNT_UNVERIFIED` and mismatch checks using `status.amount()`). |
| `isConfirmed()` with null/blank `transactionId` | `recordPollWithoutProgress(true, true)`. |
| `isPending()` | `recordPollWithoutProgress(attemptId, markUnknown=false, checkTimeout=true, timeoutReason="EXECUTION_PENDING_TIMEOUT")`. Below timeout: attempt stays `IN_FLIGHT`, `lastPolledAt`/`nextPollAt` updated (no `lastError` change). At/after timeout: `flagUnknownTimeout` sets attempt `UNKNOWN`, `lastError = "EXECUTION_PENDING_TIMEOUT"`, `nextPollAt = now + 60s`, and if mint `*_SUBMITTED` moves mint to `RECONCILIATION_REQUIRED` with `failureReason = "EXECUTION_PENDING_TIMEOUT"`. No infinite unescalated `PENDING` polling. |
| `isFailed()` | `recordDownstreamFailure(attemptId, status.status())` -> attempt `FAILED_FINAL`, mint `RECONCILIATION_REQUIRED` (`SDK_OPERATION_<status>`). |
| Any other (status `"UNKNOWN"` or unrecognized) | `recordPollWithoutProgress(true, true)`. |

`flagUnknownTimeout(pair, now, reasonCode)` details:

- Sets attempt `status = UNKNOWN`, `lastPolledAt = now`, `nextPollAt = now + 60s`, `lastError = reasonCode`, `updatedAt = now`.
- If mint still `MINT_SUBMITTED` or `TRANSFER_SUBMITTED`: sets `statusBeforeReconciliation` (prior status) and `failureReason = reasonCode`, transitions mint to `RECONCILIATION_REQUIRED` (never `FAILED`), and audits `EXECUTION_UNKNOWN_OUTCOME_TIMEOUT` (audit `reason` field is fixed string `"EXECUTION_OUTCOME_UNKNOWN_TIMEOUT"` in code, metadata `idempotencyKey`).
- In `recordPollWithoutProgressInternal`, if attempt already `SUCCEEDED` or mint `COMPLETED` -> returns immediately without changes.

### Repeated reconciliation flags and original `statusBeforeReconciliation`

`flagReconciliation` (used by execution/amount mismatch paths) does:

```text
fromStatus = mint.getStatus()
mint.setFailureReason(reason)           // always updated to latest reason code
if fromStatus != RECONCILIATION_REQUIRED:
    mint.setStatusBeforeReconciliation(fromStatus)
    stateMachine.transition(mint, RECONCILIATION_REQUIRED)
audit MINT_RECONCILIATION_FLAGGED (actor, reason/detail metadata)
```

So repeated flags on a mint already in `RECONCILIATION_REQUIRED` **do not overwrite the original `statusBeforeReconciliation`** — critical for `PAYMENT_PENDING` reopen eligibility below. (Other methods such as `recordDefinitiveRejection` and `recordDownstreamFailureInternal` only run when mint is in `*_SUBMITTED` so they likewise only write `statusBeforeReconciliation` on entry from submitted state.)

### Two-stage timeout model

1. **Immediate ambiguous outcome** (timeout, 5xx, connection error, empty/malformed body, missing txId, missing/unrecognized status): mint stays `MINT_SUBMITTED`/`TRANSFER_SUBMITTED` (never `FAILED`, never confirmed), attempt becomes `UNKNOWN` (or stays `IN_FLIGHT` on explicit pending status). Reconciliation scheduler polls by idempotency key rather than blind re-POSTing.
2. **Unresolved timeout (`app.mint.unknown-outcome-timeout`, default `15m` from `attempt.startedAt`)**: on timeout-checked paths (poll error, unknown/unrecognized status, missing status-GET `transactionId`, `NOT_FOUND` without safe retry, `prepareSafeRetry` past timeout, and **SDK-known `PENDING` polls** via `EXECUTION_PENDING_TIMEOUT`) `flagUnknownTimeout` escalates mint to `RECONCILIATION_REQUIRED` with `failureReason` = `EXECUTION_OUTCOME_UNKNOWN_TIMEOUT` or `EXECUTION_PENDING_TIMEOUT` — never directly `FAILED`.
3. **Payment window expiry** (`PaymentConfirmationService.expirePaymentIfDue` called from scheduler): transitions expired `PAYMENT_PENDING` mint to terminal `FAILED` with `failureReason = PAYMENT_WINDOW_EXPIRED` and emails customer. Only runs when `app.mint.reconciliation-enabled=true` — with reconciliation disabled (default dev), neither timeout escalation nor payment expiry runs automatically.

## Manual reconciliation (`MintWorkflowService.reconcile`)

Endpoint `POST /api/admin/mints/{mintId}/reconcile` — URL `hasRole("ADMIN")` and method `@PreAuthorize("hasRole('ADMIN')")` (on both controller and `MintWorkflowService.reconcile`). Service `@Transactional` locks `Mint` via `findByIdForUpdate`.

`ReconcileMintRequest` fields (exact record components):

- `targetStatus` `MintStatus` (`@NotNull`)
- `expectedVersion` `Long` optional (`@PositiveOrZero`)
- `reason` `String` (`@NotBlank @Size(max = 500)`) — required non-blank for every reconcile target (service also checks blank and throws `BadRequestException` `400` `BAD_REQUEST` even if called outside bean validation)
- `tokensMinted` `BigDecimal` **optional** (`@Positive @Digits(integer = 11, fraction = 8)`), with convenience 3-arg constructor passing null for it. When null, service falls back to `mint.getTokensMinted()`.

Guard sequence in `reconcile` (in exact code order):

1. `reason` non-blank and `targetStatus` non-null checks (`400` `BAD_REQUEST` in service).
2. `lockMint(mintId)` (`findByIdForUpdate`, `404` if absent) and `checkExpectedVersion` (non-null mismatch -> `409` `CONFLICT` `ConflictException`).
3. `mint.getStatus() == RECONCILIATION_REQUIRED` required (`409` `MINT_INVALID_TRANSITION` otherwise).
4. `targetStatus` must not be `RECONCILIATION_REQUIRED` and must satisfy `stateMachine.canTransition(RECONCILIATION_REQUIRED, target)` (`409` `MINT_INVALID_TRANSITION` otherwise). **Allowed targets are only `PAYMENT_PENDING`, `PAYMENT_CONFIRMED`, `MINT_CONFIRMED`, `COMPLETED`, `FAILED`.** `APPROVED`, `MINT_SUBMITTED`, `TRANSFER_SUBMITTED`, and `REJECTED` are rejected here — reconcile cannot skip `approve()` four-eyes and cannot fabricate a `*_SUBMITTED` mint status without a persisted pollable `mint_execution_attempts` row.

Evidence guards (each throws `ConflictException` -> **HTTP `409`** with problem code `CONFLICT` on failure):

| `targetStatus` | Evidence guard | Mutations applied on success |
|---|---|---|
| `COMPLETED` | Stored `transferTransactionId` non-null and non-blank. | In shared success block (below), also sets `completedAt = now` if null and `restrictionEndDate` if null (`LocalDate.now(clock) + AppConstants.RESTRICTION_DAYS` = +45 days). |
| `MINT_CONFIRMED` | Stored `mintTransactionId` non-blank AND `verifiedTokens` (`request.tokensMinted()` if non-null else stored `mint.getTokensMinted()`) is exact approved token amount via `isExactApprovedTokenAmount`: `verifiedTokens` and `tokensAmount` non-null, `verifiedTokens.signum() > 0`, `verifiedTokens.setScale(8, RoundingMode.UNNECESSARY)` succeeds (no rounding of extra decimals), and `verifiedTokens.compareTo(tokensAmount) == 0`. Mismatch or null token amount -> `409` `CONFLICT`. | Sets `tokensMinted = verifiedTokens.setScale(8, RoundingMode.UNNECESSARY)`. This resolves `MINTED_AMOUNT_UNVERIFIED` after checking the ledger and passing the verified `tokensMinted` (matching `tokensAmount`). Mint moves to `MINT_CONFIRMED` (still requires a later `/execute` call for transfer leg). |
| `PAYMENT_CONFIRMED` | Stored `providerReceipt` non-blank, stored `paidAmountKes` non-null with `paidAmountKes.compareTo(amountKes) == 0`, and stored `paymentReference` non-blank. `reconcile` **never sets `providerReceipt` itself** and never accepts payment receipt fields in `ReconcileMintRequest`. | Transitions to `PAYMENT_CONFIRMED` (does not overwrite payment receipt/paid fields). A separate `approve()` is still needed to reach `APPROVED` with four-eyes. |
| `PAYMENT_PENDING` | `statusBeforeReconciliation == PAYMENT_PENDING` AND `mintTransactionId == null` (checks `mint.getMintTransactionId() != null` fails — no mint transaction ID recorded). Both read before common fields are cleared. | Clears `paidAmountKes = null` and `paidAt = null` and refreshes `paymentExpiresAt = now.plus(mintProperties.paymentWindow())` (default 24h), then transitions to `PAYMENT_PENDING`. |
| `FAILED` | Non-blank `reason` (mandatory for all targets). | Transitions to terminal `FAILED` (`failureReason` cleared to null by common success block below — prior reason preserved in `MINT_RECONCILED` audit metadata `priorFailureReason`). |

Common side effects on successful reconcile (lines 170–204 of `MintWorkflowService`):

- Sets `reconciledBy = adminId`, `reconciledAt = now(clock)`, `statusBeforeReconciliation = null`, `failureReason = null` (`priorFailureReason` captured in local variable just before clearing for audit metadata).
- Applies target-specific assignments above (`COMPLETED` timestamps, `MINT_CONFIRMED` `tokensMinted`, `PAYMENT_PENDING` clearing/payment window), calls `stateMachine.transition(mint, target)`.
- Writes `MINT_RECONCILED` audit via `MintAuditService` (`actorType` `"ADMIN"`, `reason` trimmed request reason, metadata `{"targetStatus": target.name(), "priorFailureReason": priorFailureReason or ""}`).
- Enqueues customer `MINT_STATUS_CHANGED` notification with vars including `status = target.name()`, `notes = "Your mint request has been reviewed by our operations team. Current status: <TARGET>"`, and `transactionId = mint.getTransferTransactionId()` (note it passes `transferTransactionId` argument in `mintNotificationVars` call; on `MINT_CONFIRMED` reconcile before transfer that is typically null — customer template does not treat it as fabricated txId because none is synthesized). Dedupe key `"mint-reconciled:" + auditEvent.getId()`.
- Never synthesizes or modifies `approverId`, `approvedAt`, `executorId`, `providerReceipt`, `mintTransactionId`, or `transferTransactionId`, and never calls the SDK.

## Audit and observability

- Every state-changing transition and significant observation writes a `MintAuditEvent` row (`mint_audit_events`) with `fromStatus`, `toStatus`, `eventType`, `actorId`, `actorType` (`USER`, `ADMIN`, `PAYMENT_PROVIDER`, `SYSTEM`), `attemptId`, truncated `reason` (1000), `metadataJson` (`TEXT`), MDC `traceId` (64), and `createdAt` from `Clock`. `MintAuditEvent` is `@Immutable` and backed by PostgreSQL trigger `trg_mint_audit_immutable`.
- Read endpoints for operators (`ADMIN`, `MINT_APPROVER`, `MINT_EXECUTOR`): `GET /api/admin/mints/{mintId}/audit-events` (first 100 by `createdAt` ascending) and `GET /api/admin/mints/{mintId}/execution-attempts` (ordered `startedAt` ascending). Both check `mintRepository.existsById(mintId)` (`404` if missing).
