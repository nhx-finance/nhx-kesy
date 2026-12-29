package com.javaguy.nhx.model.dto.response;

import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.enums.MintStatus;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

public record MintWorkflowResponse(
        UUID requestId,
        MintStatus status,
        Long version,
        BigDecimal amountKes,
        BigDecimal tokensAmount,
        BigDecimal tokensMinted,
        String paymentReference,
        Instant paymentExpiresAt,
        UUID approverId,
        Instant approvedAt,
        UUID executorId,
        Instant executionStartedAt,
        String mintTransactionId,
        String transferTransactionId,
        String providerReceipt,
        UUID paymentConfirmedBy,
        Instant paidAt,
        Instant completedAt,
        String failureReason,
        String rejectionReason,
        MintStatus statusBeforeReconciliation,
        LocalDate restrictionEndDate,
        Instant createdAt) {

    public static MintWorkflowResponse from(Mint mint) {
        return new MintWorkflowResponse(
                mint.getId(),
                mint.getStatus(),
                mint.getVersion(),
                mint.getAmountKes(),
                mint.getTokensAmount(),
                mint.getTokensMinted(),
                mint.getPaymentReference(),
                mint.getPaymentExpiresAt(),
                mint.getApproverId(),
                mint.getApprovedAt(),
                mint.getExecutorId(),
                mint.getExecutionStartedAt(),
                mint.getMintTransactionId(),
                mint.getTransferTransactionId(),
                mint.getProviderReceipt(),
                mint.getPaymentConfirmedBy(),
                mint.getPaidAt(),
                mint.getCompletedAt(),
                mint.getFailureReason(),
                mint.getRejectionReason(),
                mint.getStatusBeforeReconciliation(),
                mint.getRestrictionEndDate(),
                mint.getCreatedAt());
    }
}
