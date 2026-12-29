package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.InvalidMintStatusTransitionException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.model.dto.request.ConfirmMintPaymentRequest;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.repository.MintRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class PaymentConfirmationService {

    private static final Set<MintStatus> PAYMENT_ALREADY_CONFIRMED_STATUSES = Set.of(
            MintStatus.PAYMENT_CONFIRMED, MintStatus.APPROVED, MintStatus.MINT_SUBMITTED,
            MintStatus.MINT_CONFIRMED, MintStatus.TRANSFER_SUBMITTED, MintStatus.COMPLETED);

    private final MintRepository mintRepository;
    private final MintStateMachine stateMachine;
    private final MintAuditService auditService;
    private final NotificationOutboxService notificationOutboxService;
    private final Clock clock;

    @Transactional
    public Mint confirmPayment(UUID mintId, UUID actorId, ConfirmMintPaymentRequest request) {
        validateRequestBasics(request);
        Mint mint = lockMint(mintId);
        return doConfirm(mint, actorId, "ADMIN", "MANUAL_VERIFIED", request);
    }

    @Transactional
    public Mint confirmProviderPaymentById(UUID mintId, ConfirmMintPaymentRequest request) {
        validateRequestBasics(request);
        Mint mint = lockMint(mintId);
        return doConfirm(mint, null, "PAYMENT_PROVIDER", "MPESA", request);
    }

    @Transactional
    public Mint confirmProviderPaymentByReference(String paymentReference, ConfirmMintPaymentRequest request) {
        if (paymentReference == null || paymentReference.isBlank()) {
            throw new BadRequestException("paymentReference is required");
        }
        Mint lookup = mintRepository.findByPaymentReference(paymentReference.trim())
                .orElseThrow(() -> new ResourceNotFoundException("Mint request for payment reference not found"));
        Mint mint = lockMint(lookup.getId());
        ConfirmMintPaymentRequest effective = new ConfirmMintPaymentRequest(
                paymentReference.trim(), request.providerReceipt(), request.paidAmountKes(), request.paidAt());
        return doConfirm(mint, null, "PAYMENT_PROVIDER", "MPESA", effective);
    }

    @Transactional(readOnly = true)
    public java.util.List<UUID> findExpiredPaymentPendingIds(int limit) {
        return mintRepository.findByStatusAndPaymentExpiresAtBefore(
                        MintStatus.PAYMENT_PENDING, Instant.now(clock),
                        org.springframework.data.domain.PageRequest.of(0, limit))
                .stream()
                .map(Mint::getId)
                .toList();
    }

    @Transactional
    public boolean expirePaymentIfDue(UUID mintId) {
        Mint mint = mintRepository.findByIdForUpdate(mintId).orElse(null);
        if (mint == null || mint.getStatus() != MintStatus.PAYMENT_PENDING
                || mint.getPaymentExpiresAt() == null
                || !mint.getPaymentExpiresAt().isBefore(Instant.now(clock))) {
            return false;
        }
        mint.setFailureReason("PAYMENT_WINDOW_EXPIRED");
        stateMachine.transition(mint, MintStatus.FAILED);
        auditService.record(mint, MintStatus.PAYMENT_PENDING, "PAYMENT_WINDOW_EXPIRED",
                null, "SYSTEM", null, "PAYMENT_WINDOW_EXPIRED", Map.of("paymentReference",
                        mint.getPaymentReference() != null ? mint.getPaymentReference() : ""));
        notificationOutboxService.enqueueForUser(mint.getUser(), OutboxEventType.MINT_STATUS_CHANGED,
                MintConventions.mintNotificationVars(mint, MintStatus.FAILED.name(), null,
                        "Your payment window has expired and no payment was recorded. Please submit a new mint request if you still wish to proceed."),
                "mint-payment-expired:" + mint.getId());
        return true;
    }

    private void validateRequestBasics(ConfirmMintPaymentRequest request) {
        if (request == null || request.providerReceipt() == null || request.providerReceipt().isBlank()
                || request.providerReceipt().length() > 100 || request.paidAmountKes() == null
                || request.paymentReference() == null || request.paymentReference().isBlank()
                || request.paymentReference().length() > 100) {
            throw new BadRequestException("paymentReference, providerReceipt and paidAmountKes are required");
        }
    }

    private Mint lockMint(UUID mintId) {
        return mintRepository.findByIdForUpdate(mintId)
                .orElseThrow(() -> new ResourceNotFoundException("Mint request not found"));
    }

    private Mint doConfirm(Mint mint, UUID actorId, String actorType, String paymentProvider,
                           ConfirmMintPaymentRequest request) {
        String receipt = request.providerReceipt().trim();
        BigDecimal validPaidAmount = MintConventions.scaleKesOrNull(request.paidAmountKes());

        if (receipt.equals(mint.getProviderReceipt())
                && mint.getStatus() != MintStatus.PAYMENT_PENDING
                && mint.getStatus() != MintStatus.RECONCILIATION_REQUIRED) {
            String storedRef = mint.getPaymentReference() != null ? mint.getPaymentReference().trim() : "";
            String replayRef = request.paymentReference().trim();
            boolean amountMatchesReplay = validPaidAmount != null
                    && mint.getPaidAmountKes() != null
                    && validPaidAmount.compareTo(mint.getPaidAmountKes()) == 0;
            if (!amountMatchesReplay || !storedRef.equalsIgnoreCase(replayRef)) {
                throw new ConflictException("Conflicting replay payload for an already-recorded provider receipt");
            }
            return mint;
        }

        String paidAmountText = validPaidAmount != null ? validPaidAmount.toPlainString() : null;

        var receiptOwner = mintRepository.findByProviderReceipt(receipt);
        if (receiptOwner.isPresent() && !receiptOwner.get().getId().equals(mint.getId())) {
            Mint other = receiptOwner.get();
            if (mint.getStatus() == MintStatus.RECONCILIATION_REQUIRED) {
                return mint;
            }
            if (PAYMENT_ALREADY_CONFIRMED_STATUSES.contains(mint.getStatus())) {
                throw new ConflictException("Mint payment is already confirmed with a different receipt");
            }
            if (mint.getStatus() != MintStatus.PAYMENT_PENDING) {
                stateMachine.validate(mint.getStatus(), MintStatus.RECONCILIATION_REQUIRED);
            }
            MintStatus priorStatus = mint.getStatus();
            mint.setStatusBeforeReconciliation(priorStatus);
            mint.setPaidAmountKes(validPaidAmount);
            mint.setFailureReason("DUPLICATE_PROVIDER_RECEIPT");
            stateMachine.transition(mint, MintStatus.RECONCILIATION_REQUIRED);
            Map<String, Object> meta = new HashMap<>();
            meta.put("providerReceipt", receipt);
            meta.put("conflictingMintId", other.getId().toString());
            meta.put("paidAmountKes", paidAmountText);
            auditService.record(mint, priorStatus, "PAYMENT_DUPLICATE_RECEIPT",
                    actorId, actorType, null, "DUPLICATE_PROVIDER_RECEIPT", meta);
            return mint;
        }

        if (PAYMENT_ALREADY_CONFIRMED_STATUSES.contains(mint.getStatus())) {
            throw new ConflictException("Mint payment is already confirmed with a different receipt");
        }
        if (mint.getStatus() != MintStatus.PAYMENT_PENDING) {
            throw new InvalidMintStatusTransitionException(
                    "Cannot confirm payment for mint in status " + mint.getStatus());
        }

        String expectedRef = mint.getPaymentReference() != null ? mint.getPaymentReference().trim() : "";
        String receivedRef = request.paymentReference() != null ? request.paymentReference().trim() : "";
        boolean referenceMatches = !expectedRef.isEmpty() && expectedRef.equalsIgnoreCase(receivedRef);
        boolean amountMatches = validPaidAmount != null && validPaidAmount.compareTo(mint.getAmountKes()) == 0;

        if (!referenceMatches || !amountMatches) {
            String reason = !referenceMatches ? "PAYMENT_REFERENCE_MISMATCH" : "PAYMENT_AMOUNT_MISMATCH";
            mint.setStatusBeforeReconciliation(MintStatus.PAYMENT_PENDING);
            mint.setPaidAmountKes(validPaidAmount);
            mint.setFailureReason(reason);
            stateMachine.transition(mint, MintStatus.RECONCILIATION_REQUIRED);

            Map<String, Object> meta = new HashMap<>();
            meta.put("providerReceipt", receipt);
            meta.put("paidAmountKes", paidAmountText);
            meta.put("expectedAmountKes", mint.getAmountKes().toPlainString());
            meta.put("receivedReference", receivedRef);
            meta.put("expectedReference", expectedRef);
            auditService.record(mint, MintStatus.PAYMENT_PENDING, "PAYMENT_CONFIRMATION_MISMATCH",
                    actorId, actorType, null, reason, meta);
            return mint;
        }

        mint.setProviderReceipt(receipt);
        mint.setPaidAmountKes(validPaidAmount);
        mint.setPaidAt(request.paidAt() != null ? request.paidAt() : Instant.now(clock));
        mint.setPaymentConfirmedBy(actorId);
        mint.setPaymentProvider(paymentProvider);
        mint.setFailureReason(null);

        stateMachine.transition(mint, MintStatus.PAYMENT_CONFIRMED);
        auditService.record(mint, MintStatus.PAYMENT_PENDING, "PAYMENT_CONFIRMED",
                actorId, actorType, null, null, Map.of(
                        "providerReceipt", receipt,
                        "paidAmountKes", validPaidAmount.toPlainString(),
                        "paymentProvider", paymentProvider));

        notificationOutboxService.enqueueForUser(mint.getUser(), OutboxEventType.MINT_STATUS_CHANGED,
                MintConventions.mintNotificationVars(mint, MintStatus.PAYMENT_CONFIRMED.name(), null,
                        "Your payment has been confirmed. Your mint request is now queued for approval."),
                "mint-payment-confirmed:" + mint.getId());

        return mint;
    }
}
