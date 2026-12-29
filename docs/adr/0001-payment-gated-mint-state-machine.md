# ADR 0001: Payment-gated mint state machine with four-eyes execution

- Status: Accepted
- Date: 2026-12-29 (updated after post-review hardening)

## Context

Previously, an admin could set a mint to any `MintStatus` and could call removed generic `/api/admin/mint` or `/api/admin/transfer` endpoints with an arbitrary amount and destination directly against the token SDK. Nothing tied a mint to confirmed fiat payment, a verified user wallet, or a prior approval. Timestamps and transaction IDs were sometimes fabricated or reused.

Post-review financial testing further showed two residual bypass risks: manual reconciliation could target intermediate states such as `APPROVED` or `*_SUBMITTED` (skipping `approve()` four-eyes or inventing a submitted state without a pollable attempt row), and `/execute` trusted `APPROVED` status without checking that approver/timestamp/receipt fields were populated.

## Decision

- The only execution path for minting or transferring tokens is a persisted `Mint` record owned by a user, requested with a minimum KES amount (`1,000,000.00` default, configured in `MintProperties`) and an `ACTIVE` verified wallet on the matching network.
- Explicit status machine (`MintStateMachine`, 11 `MintStatus` values):
  - Happy path: `REQUESTED -> PAYMENT_PENDING -> PAYMENT_CONFIRMED -> APPROVED -> MINT_SUBMITTED -> MINT_CONFIRMED -> TRANSFER_SUBMITTED -> COMPLETED`. API-created rows are saved in `REQUESTED` and transitioned to `PAYMENT_PENDING` inside the same transaction, so `PAYMENT_PENDING` is their committed initial state.
  - Terminal states: `REJECTED`, `FAILED`, and `COMPLETED` have no outgoing transitions.
  - `RECONCILIATION_REQUIRED` is a non-terminal holding state requiring an audited `ADMIN` resolution via `POST /api/admin/mints/{mintId}/reconcile` with a mandatory non-blank `reason` and optional `expectedVersion`.
  - Transitions are checked against an explicit allowlist and guarded by pessimistic row locks (`findByIdForUpdate`) for commands plus JPA `@Version` optimistic locking and optional `expectedVersion` checks.
- **Restricted manual reconciliation from `RECONCILIATION_REQUIRED`:** both `MintStateMachine` and `MintWorkflowService.reconcile` permit **only five** target statuses — `PAYMENT_PENDING`, `PAYMENT_CONFIRMED`, `MINT_CONFIRMED`, `COMPLETED`, and `FAILED`. `APPROVED`, `MINT_SUBMITTED`, `TRANSFER_SUBMITTED`, `REJECTED`, and self-target `RECONCILIATION_REQUIRED` are rejected with `409` `MINT_INVALID_TRANSITION`, so reconciliation can never bypass `approve()` four-eyes or fabricate `*_SUBMITTED` states that have no persisted execution attempt. Disallowed source states also fail with `409` `MINT_INVALID_TRANSITION`.
- **Per-target reconcile evidence guards** (failures throw `ConflictException` -> HTTP `409` `CONFLICT`; reconcile never sets `providerReceipt` itself and never synthesizes `approverId`, `approvedAt`, `executorId`, or chain transaction IDs):
  - `ReconcileMintRequest` has 4 fields: `targetStatus` (`@NotNull`), `expectedVersion` (`@PositiveOrZero`, optional), `reason` (`@NotBlank @Size(max=500)`), and `tokensMinted` (`@Positive @Digits(integer=11, fraction=8)` `BigDecimal`, optional — defaults to stored `mint.tokensMinted` when omitted).
  - `COMPLETED` requires non-blank stored `transferTransactionId`; sets `completedAt` and `restrictionEndDate` (`today + 45 days`, `AppConstants.RESTRICTION_DAYS`) if null.
  - `MINT_CONFIRMED` requires non-blank stored `mintTransactionId` **and** `verifiedTokens` (request `tokensMinted` if provided, else stored `tokensMinted`) that is positive, scales cleanly to 8 decimals, and equals `tokensAmount` (`compareTo == 0`). On success sets `tokensMinted` from the verified value (`setScale(8, UNNECESSARY)`). This resolves `MINTED_AMOUNT_UNVERIFIED` holds after an operator verifies the actual on-chain ledger amount.
  - `PAYMENT_CONFIRMED` requires stored non-blank `providerReceipt`, stored `paidAmountKes` equal to `amountKes` (`compareTo == 0`), and non-blank stored `paymentReference`. Mint must still pass through `approve()` to execute.
  - `PAYMENT_PENDING` reopens **only** when stored `statusBeforeReconciliation == PAYMENT_PENDING` and `mintTransactionId` is null (no chain mint recorded); clears `paidAmountKes` and `paidAt` and refreshes `paymentExpiresAt = now + paymentWindow` (default 24h).
  - `FAILED` requires the mandatory non-blank `reason` and transitions to terminal `FAILED`. On all successful reconciles, common logic sets `reconciledBy`/`reconciledAt`, clears `statusBeforeReconciliation` and `failureReason`, writes a `MINT_RECONCILED` audit event with `targetStatus` and `priorFailureReason` metadata, and enqueues a customer status email.
- **Payment confirmation as a first-class transition (`PaymentConfirmationService`):**
  - `paymentReference` is **required non-blank** on every manual and webhook confirmation (`400` `BAD_REQUEST` when blank, **even when webhook `mintId` is present**; the old substitution of stored `mint.paymentReference` when omitted is removed). `providerReceipt` (1..100 chars) and `paidAmountKes` are also required.
  - Normal confirmation requires exact trimmed `paymentReference` (case-insensitive comparison) and `paidAmountKes` equal to `amountKes`, plus unique non-blank `provider_receipt` enforced by service lookup and partial unique index `uk_mints_provider_receipt`. Amount/reference mismatches and cross-mint receipt reuse route `PAYMENT_PENDING` to `RECONCILIATION_REQUIRED` with HTTP 200 body status `RECONCILIATION_REQUIRED` without setting `provider_receipt` or crediting payment.
  - **Strict idempotent replay:** replaying a receipt already recorded on the same mint (when mint status is outside `PAYMENT_PENDING` and `RECONCILIATION_REQUIRED`) returns 200 unchanged **only if** replay `paidAmountKes` (scaled 2 decimals) equals stored `paidAmountKes` and replay `paymentReference` matches stored reference ignoring case. A conflicting replay with the same receipt but different amount or reference throws `409` `CONFLICT` and rolls back, leaving the original confirmed payment unchanged. Webhook HMAC-SHA256 (`X-Payment-Signature` over raw body) is required for automated callbacks (`503` when secret blank, `401` on bad signature).
- Public controller endpoints never accept a mint/transfer amount or destination:
  - Amount and token quantity come from `Mint` (`amountKes`, `tokensAmount` derived from configured rate, confirmed `tokensMinted`).
  - Destination comes from `mint.wallet.walletAddress` loaded from the database.
  - Wallet ownership, `ACTIVE` verified status (`isVerified()`), and network (`app.mint.network`) are re-checked at approval and at execution claim time (`MintConventions.verifyWallet`).
- **Four-eyes control and execution hard-stops (`MintExecutionTransactions.claimNextStep`):**
  - Approving (`ADMIN` or `MINT_APPROVER` at URL and method) records `approverId` and `approvedAt` and never calls the chain SDK. Executing (`ADMIN` or `MINT_EXECUTOR` at URL and method) requires a non-null human `executorId` different from `approverId`.
  - Four-eyes is checked **before** metadata hard-stops (`ForbiddenException` -> `403` always on approver self-execution). After four-eyes passes on `MINT` leg claim, `claimNextStep` requires non-null `approverId`, non-null `approvedAt`, and non-blank `providerReceipt` on an `APPROVED` row — failures throw `ConflictException` (`409` `CONFLICT`) and never call the SDK. Wallet verification runs after those checks.
  - On `MINT_CONFIRMED`, transfer execution also requires `tokensMinted` non-null and equal to `tokensAmount` before claiming a transfer attempt (mismatch flags `MINTED_AMOUNT_MISMATCH` into `RECONCILIATION_REQUIRED` without SDK HTTP).
- **Defense-in-depth authorization and chain-confirmed fields:**
  - `SecurityConfig` adds explicit admin subtree URL rules before broad `/api/admin/**` (`/api/admin/mints/*/reconcile` and `/payments/confirm` `ADMIN`; `approve`/`reject` `ADMIN`/`MINT_APPROVER`; `execute` `ADMIN`/`MINT_EXECUTOR`) alongside method `@PreAuthorize`.
  - `mintTransactionId`, `transferTransactionId`, `tokensMinted`, `completedAt`, and `restrictionEndDate` are derived only from verified execution/chain outcomes or guarded reconcile rules — never from request amount or fabricated UUIDs. `tokensMinted` is zero/unset before confirmation (`MintStatusResponse` maps null to `0`), and `dateCompleted` is `completedAt`, never `createdAt`.
  - Legacy removed endpoints (`POST /api/admin/mint`, `POST /api/admin/transfer`, and generic status PATCH `/api/admin/mints/{id}/status`) stay removed.

## Consequences

- Unverified or legacy wallet rows migrate to `PENDING_VERIFICATION` (with `verified_at` null on legacy V1 rows since V4 adds the column) and must complete proof-of-ownership verification before they can receive tokens.
- Legacy `'PENDING'` and `'CONFIRMED'` mint statuses are mapped by V5 to `PAYMENT_PENDING` (`'MINTED'` -> `MINT_CONFIRMED`, `'TRANSFERRED'` -> `COMPLETED`), so unverified legacy payment flags cannot be approved without finance payment confirmation. `LegacyMigrationIntegrationTest` verifies these mappings and V2–V7 baseline upgrades on real PostgreSQL.
- Reconcile to `MINT_CONFIRMED` does not skip transfer leg execution, and reconcile to `PAYMENT_CONFIRMED` does not skip four-eyes `approve()`. Operators resolving holds must still follow forward workflow commands.
- Some payment mismatches return HTTP 200 with hold status by design; conflicting replays return HTTP 409 so automated webhook providers/clients know not to treat an altered payload as an accepted replay. Operators must monitor `RECONCILIATION_REQUIRED` backlog and reconcile against payment provider ledgers.
- Financial invariants are enforced in both service transactions and PostgreSQL constraints (unique payment reference, unique provider receipt, positive amount checks, status/amount check constraints, foreign keys, and append-only `mint_audit_events`).
