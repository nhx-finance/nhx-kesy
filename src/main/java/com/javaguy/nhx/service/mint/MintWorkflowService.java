package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.properties.MintProperties;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.InvalidMintStatusTransitionException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.model.dto.request.ApproveMintRequest;
import com.javaguy.nhx.model.dto.request.ReconcileMintRequest;
import com.javaguy.nhx.model.dto.request.RejectMintRequest;
import com.javaguy.nhx.model.dto.response.MintAdminResponse;
import com.javaguy.nhx.model.dto.response.MintAuditEventResponse;
import com.javaguy.nhx.model.dto.response.MintExecutionAttemptResponse;
import com.javaguy.nhx.model.dto.response.MintWorkflowResponse;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.repository.MintAuditEventRepository;
import com.javaguy.nhx.repository.MintExecutionAttemptRepository;
import com.javaguy.nhx.repository.MintRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class MintWorkflowService {

    private static final Set<MintStatus> REJECTABLE_STATUSES =
            Set.of(MintStatus.REQUESTED, MintStatus.PAYMENT_PENDING, MintStatus.PAYMENT_CONFIRMED);

    private final MintRepository mintRepository;
    private final MintAuditEventRepository auditEventRepository;
    private final MintExecutionAttemptRepository attemptRepository;
    private final MintStateMachine stateMachine;
    private final MintAuditService auditService;
    private final NotificationOutboxService notificationOutboxService;
    private final MintProperties mintProperties;
    private final Clock clock;

    @Transactional
    public MintWorkflowResponse approve(UUID mintId, UUID approverId, ApproveMintRequest request) {
        Mint mint = lockMint(mintId);
        checkExpectedVersion(mint, request != null ? request.expectedVersion() : null);

        if (mint.getStatus() != MintStatus.PAYMENT_CONFIRMED) {
            throw new InvalidMintStatusTransitionException(
                    "Cannot approve mint in status " + mint.getStatus() + "; expected PAYMENT_CONFIRMED");
        }
        if (mint.getProviderReceipt() == null || mint.getProviderReceipt().isBlank()) {
            throw new InvalidMintStatusTransitionException("Cannot approve mint without a verified provider receipt");
        }
        MintConventions.verifyWallet(mint.getWallet(), mint.getUser().getId(), mintProperties.network());

        String notes = request != null ? request.notes() : null;
        mint.setApproverId(approverId);
        mint.setApprovedAt(Instant.now(clock));
        stateMachine.transition(mint, MintStatus.APPROVED);

        auditService.record(mint, MintStatus.PAYMENT_CONFIRMED, "MINT_APPROVED",
                approverId, "ADMIN", null, notes, Map.of("approverId", approverId.toString()));

        notificationOutboxService.enqueueForUser(mint.getUser(), OutboxEventType.MINT_STATUS_CHANGED,
                MintConventions.mintNotificationVars(mint, MintStatus.APPROVED.name(), null,
                        "Your mint request has been approved and is queued for execution."),
                "mint-approved:" + mint.getId());

        return MintWorkflowResponse.from(mint);
    }

    @Transactional
    public MintWorkflowResponse reject(UUID mintId, UUID actorId, RejectMintRequest request) {
        if (request == null || request.reason() == null || request.reason().isBlank()) {
            throw new BadRequestException("A rejection reason is required");
        }
        Mint mint = lockMint(mintId);
        checkExpectedVersion(mint, request.expectedVersion());

        if (!REJECTABLE_STATUSES.contains(mint.getStatus())) {
            throw new InvalidMintStatusTransitionException("Cannot reject mint in status " + mint.getStatus());
        }

        MintStatus fromStatus = mint.getStatus();
        boolean refundRequired = fromStatus == MintStatus.PAYMENT_CONFIRMED;
        mint.setRejectionReason(request.reason().trim());
        stateMachine.transition(mint, MintStatus.REJECTED);

        Map<String, Object> meta = new HashMap<>();
        meta.put("refundRequired", refundRequired);
        meta.put("rejectedFromStatus", fromStatus.name());
        auditService.record(mint, fromStatus, "MINT_REJECTED",
                actorId, "ADMIN", null, request.reason().trim(), meta);

        notificationOutboxService.enqueueForUser(mint.getUser(), OutboxEventType.MINT_STATUS_CHANGED,
                MintConventions.mintNotificationVars(mint, MintStatus.REJECTED.name(), null,
                        request.reason().trim()),
                "mint-rejected:" + mint.getId());

        return MintWorkflowResponse.from(mint);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @Transactional
    public MintWorkflowResponse reconcile(UUID mintId, UUID adminId, ReconcileMintRequest request) {
        if (request == null || request.reason() == null || request.reason().isBlank()) {
            throw new BadRequestException("A non-blank reconciliation reason is required");
        }
        if (request.targetStatus() == null) {
            throw new BadRequestException("targetStatus is required");
        }
        Mint mint = lockMint(mintId);
        checkExpectedVersion(mint, request.expectedVersion());

        if (mint.getStatus() != MintStatus.RECONCILIATION_REQUIRED) {
            throw new InvalidMintStatusTransitionException(
                    "Manual reconcile is only allowed from RECONCILIATION_REQUIRED, current status " + mint.getStatus());
        }
        MintStatus target = request.targetStatus();
        if (target == MintStatus.RECONCILIATION_REQUIRED || !stateMachine.canTransition(mint.getStatus(), target)) {
            throw new InvalidMintStatusTransitionException(
                    "Illegal reconciliation target status " + target);
        }

        if (target == MintStatus.COMPLETED
                && (mint.getTransferTransactionId() == null || mint.getTransferTransactionId().isBlank())) {
            throw new ConflictException("Cannot reconcile to COMPLETED without a real transferTransactionId");
        }
        BigDecimal verifiedTokens = request.tokensMinted() != null
                ? request.tokensMinted() : mint.getTokensMinted();
        if (target == MintStatus.MINT_CONFIRMED) {
            if (mint.getMintTransactionId() == null || mint.getMintTransactionId().isBlank()) {
                throw new ConflictException("Cannot reconcile to MINT_CONFIRMED without a real mintTransactionId");
            }
            if (!isExactApprovedTokenAmount(verifiedTokens, mint.getTokensAmount())) {
                throw new ConflictException(
                        "Cannot reconcile to MINT_CONFIRMED without verified tokensMinted matching approved token amount");
            }
        }
        if (target == MintStatus.PAYMENT_CONFIRMED) {
            if (mint.getProviderReceipt() == null || mint.getProviderReceipt().isBlank()
                    || mint.getPaidAmountKes() == null
                    || mint.getPaidAmountKes().compareTo(mint.getAmountKes()) != 0
                    || mint.getPaymentReference() == null || mint.getPaymentReference().isBlank()) {
                throw new ConflictException(
                        "Cannot reconcile to PAYMENT_CONFIRMED without matching verified payment receipt and amount");
            }
        }
        if (target == MintStatus.PAYMENT_PENDING
                && (mint.getMintTransactionId() != null
                    || mint.getStatusBeforeReconciliation() != MintStatus.PAYMENT_PENDING)) {
            throw new ConflictException(
                    "PAYMENT_PENDING can only be reopened from an unpaid payment-window reconciliation with no chain mint");
        }

        MintStatus fromStatus = mint.getStatus();
        Instant now = Instant.now(clock);
        String priorFailureReason = mint.getFailureReason();
        mint.setReconciledBy(adminId);
        mint.setReconciledAt(now);
        mint.setStatusBeforeReconciliation(null);
        mint.setFailureReason(null);
        if (target == MintStatus.COMPLETED) {
            if (mint.getCompletedAt() == null) {
                mint.setCompletedAt(now);
            }
            if (mint.getRestrictionEndDate() == null) {
                mint.setRestrictionEndDate(java.time.LocalDate.now(clock).plusDays(com.javaguy.nhx.util.AppConstants.RESTRICTION_DAYS));
            }
        }
        if (target == MintStatus.MINT_CONFIRMED) {
            mint.setTokensMinted(verifiedTokens.setScale(8, java.math.RoundingMode.UNNECESSARY));
        }
        if (target == MintStatus.PAYMENT_PENDING) {
            mint.setPaidAmountKes(null);
            mint.setPaidAt(null);
            mint.setPaymentExpiresAt(now.plus(mintProperties.paymentWindow()));
        }

        stateMachine.transition(mint, target);

        var auditEvent = auditService.record(mint, fromStatus, "MINT_RECONCILED",
                adminId, "ADMIN", null, request.reason().trim(), Map.of(
                        "targetStatus", target.name(),
                        "priorFailureReason", priorFailureReason != null ? priorFailureReason : ""));

        notificationOutboxService.enqueueForUser(mint.getUser(), OutboxEventType.MINT_STATUS_CHANGED,
                MintConventions.mintNotificationVars(mint, target.name(), mint.getTransferTransactionId(),
                        "Your mint request has been reviewed by our operations team. Current status: " + target.name()),
                "mint-reconciled:" + auditEvent.getId());

        return MintWorkflowResponse.from(mint);
    }

    @Transactional(readOnly = true)
    public Page<MintAdminResponse> listMints(MintStatus status, int page, int size) {
        Pageable pageable = PageRequest.of(page, size,
                Sort.by(Sort.Order.desc("createdAt"), Sort.Order.asc("id")));
        Page<Mint> mints = status != null
                ? mintRepository.findByStatus(status, pageable)
                : mintRepository.findAll(pageable);
        return mints.map(this::toAdminResponse);
    }

    @Transactional(readOnly = true)
    public List<MintAuditEventResponse> getAuditEvents(UUID mintId) {
        if (!mintRepository.existsById(mintId)) {
            throw new ResourceNotFoundException("Mint request not found");
        }
        return auditEventRepository
                .findByMintIdOrderByCreatedAtAsc(mintId, PageRequest.of(0, 100))
                .stream()
                .map(MintAuditEventResponse::from)
                .toList();
    }

    @Transactional(readOnly = true)
    public List<MintExecutionAttemptResponse> getExecutionAttempts(UUID mintId) {
        if (!mintRepository.existsById(mintId)) {
            throw new ResourceNotFoundException("Mint request not found");
        }
        return attemptRepository.findByMintIdOrderByStartedAtAsc(mintId)
                .stream()
                .map(MintExecutionAttemptResponse::from)
                .toList();
    }

    private Mint lockMint(UUID mintId) {
        return mintRepository.findByIdForUpdate(mintId)
                .orElseThrow(() -> new ResourceNotFoundException("Mint request not found"));
    }

    static void checkExpectedVersion(Mint mint, Long expectedVersion) {
        if (expectedVersion != null && expectedVersion != mint.getVersion()) {
            throw new ConflictException("Concurrent modification: expected version " + expectedVersion
                    + " but was " + mint.getVersion());
        }
    }

    private MintAdminResponse toAdminResponse(Mint mint) {
        return MintAdminResponse.builder()
                .requestId(mint.getId())
                .userId(mint.getUser() != null ? mint.getUser().getId() : null)
                .userEmail(mint.getUser() != null ? mint.getUser().getEmail() : null)
                .walletAddress(mint.getWallet() != null ? mint.getWallet().getWalletAddress() : null)
                .amountKes(mint.getAmountKes())
                .status(mint.getStatus())
                .dateInitiated(mint.getDateInitiated())
                .treasuryTransactionId(mint.getTreasuryTransactionId())
                .createdAt(mint.getCreatedAt())
                .version(mint.getVersion())
                .tokensAmount(mint.getTokensAmount())
                .tokensMinted(mint.getTokensMinted())
                .paymentReference(mint.getPaymentReference())
                .paymentExpiresAt(mint.getPaymentExpiresAt())
                .approverId(mint.getApproverId())
                .approvedAt(mint.getApprovedAt())
                .executorId(mint.getExecutorId())
                .executionStartedAt(mint.getExecutionStartedAt())
                .completedAt(mint.getCompletedAt())
                .mintTransactionId(mint.getMintTransactionId())
                .transferTransactionId(mint.getTransferTransactionId())
                .failureReason(mint.getFailureReason())
                .rejectionReason(mint.getRejectionReason())
                .build();
    }

    private boolean isExactApprovedTokenAmount(BigDecimal candidate, BigDecimal expected) {
        if (candidate == null || expected == null || candidate.signum() <= 0) {
            return false;
        }
        try {
            candidate.setScale(8, java.math.RoundingMode.UNNECESSARY);
            return candidate.compareTo(expected) == 0;
        } catch (ArithmeticException e) {
            return false;
        }
    }
}
