package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.properties.MintProperties;
import com.javaguy.nhx.config.properties.SdkProperties;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ForbiddenException;
import com.javaguy.nhx.exception.custom.InvalidMintStatusTransitionException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.model.dto.response.MintWorkflowResponse;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.MintExecutionAttempt;
import com.javaguy.nhx.model.enums.ExecutionAttemptStatus;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.model.enums.MintStep;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.repository.MintExecutionAttemptRepository;
import com.javaguy.nhx.repository.MintRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import com.javaguy.nhx.util.AppConstants;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
@RequiredArgsConstructor
public class MintExecutionTransactions {

    private static final Set<String> CONFIRMED_STATES =
            Set.of("CONFIRMED", "COMPLETED", "SUCCESS", "SUCCEEDED");
    private static final Set<String> PENDING_STATES =
            Set.of("PENDING", "PROCESSING", "SUBMITTED", "ACCEPTED", "IN_PROGRESS", "QUEUED");
    private static final Set<String> FAILED_STATES =
            Set.of("FAILED", "REJECTED", "CANCELLED", "CANCELED");

    private final MintRepository mintRepository;
    private final MintExecutionAttemptRepository attemptRepository;
    private final MintStateMachine stateMachine;
    private final MintAuditService auditService;
    private final NotificationOutboxService notificationOutboxService;
    private final MintProperties mintProperties;
    private final SdkProperties sdkProperties;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    public record AttemptWork(UUID attemptId, UUID mintId, MintStep step, String amount,
                              String destination, String idempotencyKey) {
    }

    public record ClaimResult(boolean shouldExecute, AttemptWork work, MintWorkflowResponse currentState) {
    }

    public record DueAttempt(UUID attemptId, UUID mintId, MintStep step, String idempotencyKey, Instant startedAt) {
    }

    @Transactional
    public ClaimResult claimNextStep(UUID mintId, UUID executorId, Long expectedVersion, boolean requireActor) {
        Mint mint = lockMint(mintId);
        MintWorkflowService.checkExpectedVersion(mint, expectedVersion);

        if (mint.getStatus() == MintStatus.COMPLETED) {
            return new ClaimResult(false, null, MintWorkflowResponse.from(mint));
        }
        if (mint.getStatus() == MintStatus.MINT_SUBMITTED || mint.getStatus() == MintStatus.TRANSFER_SUBMITTED) {
            if (requireActor && (executorId == null || executorId.equals(mint.getApproverId()))) {
                throw new ForbiddenException("Approver and executor must be different principals");
            }
            return new ClaimResult(false, null, MintWorkflowResponse.from(mint));
        }

        MintStep step;
        if (mint.getStatus() == MintStatus.APPROVED) {
            step = MintStep.MINT;
        } else if (mint.getStatus() == MintStatus.MINT_CONFIRMED) {
            if (mint.getTokensMinted() == null
                    || mint.getTokensMinted().compareTo(mint.getTokensAmount()) != 0) {
                flagReconciliation(mint, "MINTED_AMOUNT_MISMATCH", executorId, "ADMIN",
                        "Confirmed minted token amount differs from approved token amount");
                return new ClaimResult(false, null, MintWorkflowResponse.from(mint));
            }
            step = MintStep.TRANSFER;
        } else {
            throw new InvalidMintStatusTransitionException(
                    "Cannot execute mint in status " + mint.getStatus());
        }

        if ((requireActor && executorId == null)
                || (executorId != null && executorId.equals(mint.getApproverId()))) {
            throw new ForbiddenException("Approver and executor must be different principals");
        }
        if (step == MintStep.MINT) {
            if (mint.getApproverId() == null || mint.getApprovedAt() == null) {
                throw new ConflictException("Approved mint is missing approver identity or approval timestamp");
            }
            if (mint.getProviderReceipt() == null || mint.getProviderReceipt().isBlank()) {
                throw new ConflictException("Cannot execute mint without a confirmed payment receipt");
            }
        }
        MintConventions.verifyWallet(mint.getWallet(), mint.getUser().getId(), mintProperties.network());

        var existing = attemptRepository.findByMintIdAndStep(mintId, step);
        if (existing.isPresent()) {
            return new ClaimResult(false, null, MintWorkflowResponse.from(mint));
        }

        String idempotencyKey = (step == MintStep.MINT ? "kesy-mint-" : "kesy-transfer-") + mintId;
        String amount = MintConventions.formatAmount(mint.getTokensAmount());
        String destination = step == MintStep.TRANSFER ? mint.getWallet().getWalletAddress() : null;
        String requestHash = MintConventions.sha256Hex(
                step.name() + "|" + amount + "|" + (destination != null ? destination : "") + "|" + idempotencyKey);

        Instant now = Instant.now(clock);
        MintExecutionAttempt attempt = MintExecutionAttempt.builder()
                .id(UUID.randomUUID())
                .mint(mint)
                .step(step)
                .idempotencyKey(idempotencyKey)
                .requestHash(requestHash)
                .status(ExecutionAttemptStatus.IN_FLIGHT)
                .attemptCount(1)
                .startedAt(now)
                .updatedAt(now)
                .nextPollAt(now.plus(sdkProperties.readTimeout()).plusSeconds(5))
                .version(0L)
                .build();
        attemptRepository.save(attempt);

        if (step == MintStep.MINT) {
            mint.setExecutorId(executorId);
        }
        if (mint.getExecutionStartedAt() == null) {
            mint.setExecutionStartedAt(now);
        }

        MintStatus fromStatus = mint.getStatus();
        MintStatus toStatus = step == MintStep.MINT ? MintStatus.MINT_SUBMITTED : MintStatus.TRANSFER_SUBMITTED;
        stateMachine.transition(mint, toStatus);

        Map<String, Object> meta = new HashMap<>();
        meta.put("idempotencyKey", idempotencyKey);
        meta.put("requestHash", requestHash);
        meta.put("amount", amount);
        meta.put("step", step.name());
        if (destination != null) {
            meta.put("destination", destination);
        }
        auditService.record(mint, fromStatus, toStatus.name(), executorId, "ADMIN",
                attempt.getId(), null, meta);

        AttemptWork work = new AttemptWork(attempt.getId(), mintId, step, amount, destination, idempotencyKey);
        return new ClaimResult(true, work, MintWorkflowResponse.from(mint));
    }

    @Transactional
    public MintWorkflowResponse recordHttpOutcome(UUID attemptId, String responseBody) {
        Instant now = Instant.now(clock);
        if (responseBody == null || responseBody.isBlank()) {
            return recordUnknownInternal(attemptId, "EMPTY_SDK_RESPONSE", now);
        }

        ParsedBody parsed = parseBody(responseBody);
        if (!parsed.jsonObject()) {
            return recordUnknownInternal(attemptId, "MALFORMED_SDK_RESPONSE", now);
        }
        if (parsed.status() != null && PENDING_STATES.contains(parsed.status())) {
            Pair pair = lockPair(attemptId);
            Mint mint = pair.mint();
            MintExecutionAttempt attempt = pair.attempt();
            if (attempt.getStatus() == ExecutionAttemptStatus.SUCCEEDED) {
                return MintWorkflowResponse.from(mint);
            }
            attempt.setStatus(ExecutionAttemptStatus.IN_FLIGHT);
            if (parsed.txId() != null) {
                attempt.setTransactionId(MintConventions.truncate(parsed.txId(), 128));
            }
            attempt.setResponseBody(MintConventions.truncate(responseBody, 2000));
            attempt.setLastError(null);
            attempt.setLastPolledAt(now);
            attempt.setNextPollAt(now.plusSeconds(pollBackoffSeconds(attempt.getAttemptCount())));
            attempt.setUpdatedAt(now);
            return MintWorkflowResponse.from(mint);
        }
        if (parsed.status() != null && FAILED_STATES.contains(parsed.status())) {
            return recordDownstreamFailureInternal(attemptId, "SDK_OPERATION_" + parsed.status(), now);
        }
        if (parsed.txId() == null) {
            return recordUnknownInternal(attemptId, "MISSING_TRANSACTION_ID", now);
        }
        if (parsed.status() != null && CONFIRMED_STATES.contains(parsed.status())) {
            return applyConfirmation(attemptId, parsed.txId(), parsed.amount(), responseBody, now);
        }
        return recordUnknownInternal(attemptId,
                parsed.status() == null ? "MISSING_SDK_STATUS" : "UNRECOGNIZED_SDK_STATUS", now);
    }

    @Transactional
    public MintWorkflowResponse recordChainConfirmation(UUID attemptId, String transactionId,
                                                        BigDecimal reportedAmount, String rawBody) {
        if (transactionId == null || transactionId.isBlank()) {
            return recordUnknownOutcome(attemptId, "MISSING_TRANSACTION_ID");
        }
        return applyConfirmation(attemptId, transactionId, reportedAmount, rawBody, Instant.now(clock));
    }

    @Transactional
    public MintWorkflowResponse recordUnknownOutcome(UUID attemptId, String safeError) {
        return recordUnknownInternal(attemptId, safeError, Instant.now(clock));
    }

    @Transactional
    public MintWorkflowResponse recordDefinitiveRejection(UUID attemptId, int httpStatus) {
        Instant now = Instant.now(clock);
        Pair pair = lockPair(attemptId);
        Mint mint = pair.mint();
        MintExecutionAttempt attempt = pair.attempt();
        if (attempt.getStatus() == ExecutionAttemptStatus.SUCCEEDED) {
            return MintWorkflowResponse.from(mint);
        }

        attempt.setStatus(ExecutionAttemptStatus.FAILED_FINAL);
        attempt.setLastError("SDK_REJECTED_HTTP_" + httpStatus);
        attempt.setNextPollAt(null);
        attempt.setLastPolledAt(now);
        attempt.setUpdatedAt(now);

        if (mint.getStatus() == MintStatus.MINT_SUBMITTED || mint.getStatus() == MintStatus.TRANSFER_SUBMITTED) {
            MintStatus fromStatus = mint.getStatus();
            mint.setStatusBeforeReconciliation(fromStatus);
            mint.setFailureReason("SDK_REJECTED_HTTP_" + httpStatus);
            stateMachine.transition(mint, MintStatus.RECONCILIATION_REQUIRED);
            auditService.record(mint, fromStatus, "EXECUTION_DEFINITIVE_REJECTED",
                    null, "SYSTEM", attemptId, attempt.getLastError(),
                    Map.of("httpStatus", httpStatus, "idempotencyKey", attempt.getIdempotencyKey()));
        }
        return MintWorkflowResponse.from(mint);
    }

    @Transactional
    public MintWorkflowResponse recordDownstreamFailure(UUID attemptId, String statusLabel) {
        return recordDownstreamFailureInternal(attemptId, "SDK_OPERATION_" + statusLabel, Instant.now(clock));
    }

    @Transactional(readOnly = true)
    public List<DueAttempt> getDueAttemptSnapshots(int limit) {
        Instant now = Instant.now(clock);
        return attemptRepository.findByStatusInAndNextPollAtLessThanEqualOrderByNextPollAtAsc(
                        List.of(ExecutionAttemptStatus.IN_FLIGHT, ExecutionAttemptStatus.UNKNOWN),
                        now, PageRequest.of(0, limit))
                .stream()
                .map(a -> new DueAttempt(a.getId(), a.getMint().getId(), a.getStep(),
                        a.getIdempotencyKey(), a.getStartedAt()))
                .toList();
    }

    @Transactional
    public AttemptWork prepareSafeRetry(UUID attemptId) {
        Pair pair = lockPair(attemptId);
        Mint mint = pair.mint();
        MintExecutionAttempt attempt = pair.attempt();
        Instant now = Instant.now(clock);

        if (attempt.getStatus() == ExecutionAttemptStatus.SUCCEEDED
                || (mint.getStatus() != MintStatus.MINT_SUBMITTED
                    && mint.getStatus() != MintStatus.TRANSFER_SUBMITTED)
                || attempt.getNextPollAt() == null
                || attempt.getNextPollAt().isAfter(now)) {
            return null;
        }
        Duration age = Duration.between(attempt.getStartedAt(), now);
        if (age.compareTo(mintProperties.unknownOutcomeTimeout()) >= 0) {
            flagUnknownTimeout(pair, now, "EXECUTION_OUTCOME_UNKNOWN_TIMEOUT");
            return null;
        }

        attempt.setAttemptCount(attempt.getAttemptCount() + 1);
        attempt.setLastPolledAt(now);
        long backoffSeconds = Math.max(pollBackoffSeconds(attempt.getAttemptCount()),
                sdkProperties.readTimeout().toSeconds() + 5);
        attempt.setNextPollAt(now.plusSeconds(backoffSeconds));
        attempt.setUpdatedAt(now);

        String amount = MintConventions.formatAmount(mint.getTokensAmount());
        String destination = attempt.getStep() == MintStep.TRANSFER
                ? mint.getWallet().getWalletAddress() : null;
        return new AttemptWork(attempt.getId(), mint.getId(), attempt.getStep(), amount,
                destination, attempt.getIdempotencyKey());
    }

    /**
     * Updates poll bookkeeping without moving the mint out of SUBMITTED unless outcome has stayed
     * unknown past unknownOutcomeTimeout (when flagUnknownOnTimeout is true).
     */
    @Transactional
    public void recordPollWithoutProgress(UUID attemptId, boolean markUnknown, boolean checkTimeout) {
        recordPollWithoutProgressInternal(attemptId, markUnknown, checkTimeout, "EXECUTION_OUTCOME_UNKNOWN_TIMEOUT");
    }

    @Transactional
    public void recordPollWithoutProgress(UUID attemptId, boolean markUnknown, boolean checkTimeout,
                                          String timeoutReason) {
        recordPollWithoutProgressInternal(attemptId, markUnknown, checkTimeout, timeoutReason);
    }

    private void recordPollWithoutProgressInternal(UUID attemptId, boolean markUnknown, boolean checkTimeout,
                                                   String timeoutReason) {
        Instant now = Instant.now(clock);
        Pair pair = lockPair(attemptId);
        Mint mint = pair.mint();
        MintExecutionAttempt attempt = pair.attempt();
        if (attempt.getStatus() == ExecutionAttemptStatus.SUCCEEDED
                || mint.getStatus() == MintStatus.COMPLETED) {
            return;
        }

        if (checkTimeout
                && Duration.between(attempt.getStartedAt(), now).compareTo(mintProperties.unknownOutcomeTimeout()) >= 0) {
            flagUnknownTimeout(pair, now, timeoutReason);
            return;
        }

        if (markUnknown && attempt.getStatus() == ExecutionAttemptStatus.IN_FLIGHT) {
            attempt.setStatus(ExecutionAttemptStatus.UNKNOWN);
        }
        attempt.setLastPolledAt(now);
        attempt.setNextPollAt(now.plusSeconds(pollBackoffSeconds(attempt.getAttemptCount())));
        attempt.setUpdatedAt(now);
    }

    private void flagUnknownTimeout(Pair pair, Instant now, String reasonCode) {
        Mint mint = pair.mint();
        MintExecutionAttempt attempt = pair.attempt();
        attempt.setStatus(ExecutionAttemptStatus.UNKNOWN);
        attempt.setLastPolledAt(now);
        attempt.setNextPollAt(now.plusSeconds(60));
        attempt.setLastError(reasonCode);
        attempt.setUpdatedAt(now);

        if (mint.getStatus() == MintStatus.MINT_SUBMITTED || mint.getStatus() == MintStatus.TRANSFER_SUBMITTED) {
            MintStatus fromStatus = mint.getStatus();
            mint.setStatusBeforeReconciliation(fromStatus);
            mint.setFailureReason(reasonCode);
            stateMachine.transition(mint, MintStatus.RECONCILIATION_REQUIRED);
            auditService.record(mint, fromStatus, "EXECUTION_UNKNOWN_OUTCOME_TIMEOUT",
                    null, "SYSTEM", attempt.getId(), "EXECUTION_OUTCOME_UNKNOWN_TIMEOUT",
                    Map.of("idempotencyKey", attempt.getIdempotencyKey()));
        }
    }

    private MintWorkflowResponse recordUnknownInternal(UUID attemptId, String safeError, Instant now) {
        Pair pair = lockPair(attemptId);
        Mint mint = pair.mint();
        MintExecutionAttempt attempt = pair.attempt();
        if (attempt.getStatus() == ExecutionAttemptStatus.SUCCEEDED) {
            return MintWorkflowResponse.from(mint);
        }

        String safe = MintConventions.truncate(
                safeError != null ? safeError : "SDK_AMBIGUOUS_OUTCOME", 200);
        attempt.setStatus(ExecutionAttemptStatus.UNKNOWN);
        attempt.setLastError(safe);
        attempt.setLastPolledAt(now);
        attempt.setNextPollAt(now.plusSeconds(pollBackoffSeconds(attempt.getAttemptCount())));
        attempt.setUpdatedAt(now);

        auditService.record(mint, mint.getStatus(), "EXECUTION_OUTCOME_UNKNOWN",
                null, "SYSTEM", attemptId, safe,
                Map.of("idempotencyKey", attempt.getIdempotencyKey()));
        return MintWorkflowResponse.from(mint);
    }

    private MintWorkflowResponse recordDownstreamFailureInternal(UUID attemptId, String reason, Instant now) {
        Pair pair = lockPair(attemptId);
        Mint mint = pair.mint();
        MintExecutionAttempt attempt = pair.attempt();
        if (attempt.getStatus() == ExecutionAttemptStatus.SUCCEEDED) {
            return MintWorkflowResponse.from(mint);
        }

        attempt.setStatus(ExecutionAttemptStatus.FAILED_FINAL);
        attempt.setLastError(MintConventions.truncate(reason, 500));
        attempt.setNextPollAt(null);
        attempt.setLastPolledAt(now);
        attempt.setUpdatedAt(now);

        if (mint.getStatus() == MintStatus.MINT_SUBMITTED || mint.getStatus() == MintStatus.TRANSFER_SUBMITTED) {
            MintStatus fromStatus = mint.getStatus();
            mint.setStatusBeforeReconciliation(fromStatus);
            mint.setFailureReason(MintConventions.truncate(reason, 500));
            stateMachine.transition(mint, MintStatus.RECONCILIATION_REQUIRED);
            auditService.record(mint, fromStatus, "EXECUTION_DOWNSTREAM_FAILED",
                    null, "SYSTEM", attemptId, reason,
                    Map.of("idempotencyKey", attempt.getIdempotencyKey()));
        }
        return MintWorkflowResponse.from(mint);
    }

    private MintWorkflowResponse applyConfirmation(UUID attemptId, String txId, BigDecimal reportedAmount,
                                                   String rawBody, Instant now) {
        Pair pair = lockPair(attemptId);
        Mint mint = pair.mint();
        MintExecutionAttempt attempt = pair.attempt();
        String cleanTxId = MintConventions.truncate(txId.trim(), 128);

        if (attempt.getStep() == MintStep.MINT) {
            if (mint.getStatus() == MintStatus.MINT_CONFIRMED
                    && cleanTxId.equals(mint.getMintTransactionId())) {
                if (attempt.getStatus() != ExecutionAttemptStatus.SUCCEEDED) {
                    markAttemptSucceeded(attempt, cleanTxId, rawBody, now);
                }
                return MintWorkflowResponse.from(mint);
            }

            if (mint.getStatus() == MintStatus.MINT_SUBMITTED && reportedAmount == null) {
                mint.setMintTransactionId(cleanTxId);
                attempt.setStatus(ExecutionAttemptStatus.UNKNOWN);
                attempt.setTransactionId(cleanTxId);
                attempt.setResponseBody(MintConventions.truncate(rawBody, 2000));
                attempt.setLastError("MINTED_AMOUNT_UNVERIFIED");
                attempt.setLastPolledAt(now);
                attempt.setUpdatedAt(now);
                flagReconciliation(mint, "MINTED_AMOUNT_UNVERIFIED", null, "SYSTEM",
                        "Chain confirmation lacked reported token amount; operator must verify on-chain amount");
                return MintWorkflowResponse.from(mint);
            }

            if (mint.getStatus() == MintStatus.MINT_SUBMITTED
                    && reportedAmount != null
                    && reportedAmount.compareTo(mint.getTokensAmount()) != 0) {
                attempt.setStatus(ExecutionAttemptStatus.UNKNOWN);
                attempt.setLastError("MINTED_AMOUNT_MISMATCH");
                attempt.setLastPolledAt(now);
                attempt.setUpdatedAt(now);
                flagReconciliation(mint, "MINTED_AMOUNT_MISMATCH", mint.getExecutorId(), "SYSTEM",
                        "SDK reported amount " + reportedAmount.toPlainString()
                                + " differs from expected " + mint.getTokensAmount().toPlainString());
                return MintWorkflowResponse.from(mint);
            }

            if (mint.getStatus() != MintStatus.MINT_SUBMITTED) {
                if (mint.getMintTransactionId() == null) {
                    mint.setMintTransactionId(cleanTxId);
                }
                boolean alreadySucceeded = attempt.getStatus() == ExecutionAttemptStatus.SUCCEEDED;
                markAttemptSucceeded(attempt, cleanTxId, rawBody, now);
                if (reportedAmount != null && reportedAmount.compareTo(mint.getTokensAmount()) == 0) {
                    mint.setTokensMinted(reportedAmount.setScale(8, java.math.RoundingMode.UNNECESSARY));
                } else if (mint.getTokensMinted() == null) {
                    mint.setFailureReason("MINTED_AMOUNT_UNVERIFIED");
                }
                if (!alreadySucceeded) {
                    auditService.record(mint, mint.getStatus(), "LATE_CHAIN_CONFIRMATION_OBSERVED",
                            null, "SYSTEM", attemptId, "Mint confirmed by chain while mint status was "
                                    + mint.getStatus(), Map.of("transactionId", cleanTxId));
                }
                return MintWorkflowResponse.from(mint);
            }

            markAttemptSucceeded(attempt, cleanTxId, rawBody, now);
            mint.setMintTransactionId(cleanTxId);
            mint.setTokensMinted(reportedAmount.setScale(8, java.math.RoundingMode.UNNECESSARY));
            stateMachine.transition(mint, MintStatus.MINT_CONFIRMED);
            auditService.record(mint, MintStatus.MINT_SUBMITTED, "MINT_CONFIRMED",
                    mint.getExecutorId(), "SYSTEM", attemptId, null, Map.of("transactionId", cleanTxId));
            notificationOutboxService.enqueueForUser(mint.getUser(), OutboxEventType.MINT_STATUS_CHANGED,
                    MintConventions.mintNotificationVars(mint, MintStatus.MINT_CONFIRMED.name(), cleanTxId,
                            "Your KESY tokens have been minted and are awaiting transfer to your wallet."),
                    "mint-confirmed:" + mint.getId());
            return MintWorkflowResponse.from(mint);
        }

        if (mint.getStatus() == MintStatus.COMPLETED
                && cleanTxId.equals(mint.getTransferTransactionId())) {
            markAttemptSucceeded(attempt, cleanTxId, rawBody, now);
            return MintWorkflowResponse.from(mint);
        }
        if (mint.getStatus() != MintStatus.TRANSFER_SUBMITTED) {
            if (mint.getTransferTransactionId() == null) {
                mint.setTransferTransactionId(cleanTxId);
            }
            boolean alreadySucceeded = attempt.getStatus() == ExecutionAttemptStatus.SUCCEEDED;
            markAttemptSucceeded(attempt, cleanTxId, rawBody, now);
            if (!alreadySucceeded) {
                auditService.record(mint, mint.getStatus(), "LATE_CHAIN_CONFIRMATION_OBSERVED",
                        null, "SYSTEM", attemptId, "Transfer confirmed by chain while mint status was "
                                + mint.getStatus(), Map.of("transactionId", cleanTxId));
            }
            return MintWorkflowResponse.from(mint);
        }

        markAttemptSucceeded(attempt, cleanTxId, rawBody, now);
        mint.setTransferTransactionId(cleanTxId);
        mint.setCompletedAt(now);
        mint.setRestrictionEndDate(LocalDate.now(clock).plusDays(AppConstants.RESTRICTION_DAYS));
        stateMachine.transition(mint, MintStatus.COMPLETED);
        Map<String, Object> meta = new HashMap<>();
        meta.put("transactionId", cleanTxId);
        meta.put("restrictionEndDate", mint.getRestrictionEndDate().toString());
        auditService.record(mint, MintStatus.TRANSFER_SUBMITTED, "MINT_COMPLETED",
                mint.getExecutorId(), "SYSTEM", attemptId, null, meta);
        notificationOutboxService.enqueueForUser(mint.getUser(), OutboxEventType.MINT_STATUS_CHANGED,
                MintConventions.mintNotificationVars(mint, MintStatus.COMPLETED.name(), cleanTxId,
                        "Your KESY tokens have been transferred to your wallet."),
                "mint-completed:" + mint.getId());
        return MintWorkflowResponse.from(mint);
    }

    private void markAttemptSucceeded(MintExecutionAttempt attempt, String txId, String rawBody, Instant now) {
        attempt.setStatus(ExecutionAttemptStatus.SUCCEEDED);
        attempt.setTransactionId(txId);
        attempt.setResponseBody(MintConventions.truncate(rawBody, 2000));
        attempt.setLastError(null);
        attempt.setNextPollAt(null);
        attempt.setLastPolledAt(now);
        attempt.setUpdatedAt(now);
    }

    private void flagReconciliation(Mint mint, String reason, UUID actorId, String actorType, String detail) {
        MintStatus fromStatus = mint.getStatus();
        mint.setFailureReason(reason);
        if (fromStatus != MintStatus.RECONCILIATION_REQUIRED) {
            mint.setStatusBeforeReconciliation(fromStatus);
            stateMachine.transition(mint, MintStatus.RECONCILIATION_REQUIRED);
        }
        auditService.record(mint, fromStatus, "MINT_RECONCILIATION_FLAGGED",
                actorId, actorType, null, detail != null ? detail : reason,
                Map.of("reason", reason));
    }

    private long pollBackoffSeconds(int attemptCount) {
        long base = 15L;
        long factor = Math.min(Math.max(attemptCount, 1), 8);
        return Math.min(120L, base * factor);
    }

    private record Pair(Mint mint, MintExecutionAttempt attempt) {
    }

    private Pair lockPair(UUID attemptId) {
        MintExecutionAttempt probe = attemptRepository.findById(attemptId)
                .orElseThrow(() -> new ResourceNotFoundException("Execution attempt not found"));
        UUID mintId = probe.getMint().getId();
        Mint mint = lockMint(mintId);
        MintExecutionAttempt attempt = attemptRepository.findByIdForUpdate(attemptId)
                .orElseThrow(() -> new ResourceNotFoundException("Execution attempt not found"));
        return new Pair(mint, attempt);
    }

    private Mint lockMint(UUID mintId) {
        return mintRepository.findByIdForUpdate(mintId)
                .orElseThrow(() -> new ResourceNotFoundException("Mint request not found"));
    }

    private record ParsedBody(boolean jsonObject, String txId, String status, BigDecimal amount) {
    }

    private ParsedBody parseBody(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            if (root == null || !root.isObject()) {
                return new ParsedBody(false, null, null, null);
            }
            String txId = AdminMintService.extractTransactionId(root);
            String statusText = null;
            JsonNode statusNode = root.get("status");
            if (statusNode != null && !statusNode.isNull() && statusNode.asText() != null) {
                statusText = statusNode.asText().trim().toUpperCase(Locale.ROOT);
                if (statusText.isEmpty()) {
                    statusText = null;
                }
            }
            BigDecimal amount = AdminMintService.extractAmount(root);
            return new ParsedBody(true, txId, statusText, amount);
        } catch (JacksonException e) {
            return new ParsedBody(false, null, null, null);
        }
    }

}
