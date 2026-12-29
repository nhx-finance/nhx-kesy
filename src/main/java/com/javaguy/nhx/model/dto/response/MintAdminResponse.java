package com.javaguy.nhx.model.dto.response;

import com.javaguy.nhx.model.enums.MintStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MintAdminResponse {
    private UUID requestId;
    private UUID userId;
    private String userEmail;
    private String walletAddress;
    private BigDecimal amountKes;
    private MintStatus status;
    private LocalDate dateInitiated;
    private String treasuryTransactionId;
    private Instant createdAt;
    private Long version;
    private BigDecimal tokensAmount;
    private BigDecimal tokensMinted;
    private String paymentReference;
    private Instant paymentExpiresAt;
    private UUID approverId;
    private Instant approvedAt;
    private UUID executorId;
    private Instant executionStartedAt;
    private Instant completedAt;
    private String mintTransactionId;
    private String transferTransactionId;
    private String failureReason;
    private String rejectionReason;
}
