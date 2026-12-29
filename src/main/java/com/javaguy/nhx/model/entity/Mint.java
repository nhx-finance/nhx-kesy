package com.javaguy.nhx.model.entity;

import com.javaguy.nhx.model.enums.MintStatus;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.jpa.domain.support.AuditingEntityListener;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

@Entity
@Table(name = "mints")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@EntityListeners(AuditingEntityListener.class)
public class Mint {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "wallet_id", nullable = false)
    private Wallet wallet;

    @Column(name = "amount_kes", nullable = false, precision = 19, scale = 2)
    private BigDecimal amountKes;

    @Column(name = "tokens_amount", nullable = false, precision = 19, scale = 8)
    private BigDecimal tokensAmount;

    @Column(name = "tokens_minted", precision = 19, scale = 8)
    private BigDecimal tokensMinted;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 40)
    private MintStatus status;

    @Column(name = "date_initiated", nullable = false)
    private LocalDate dateInitiated;

    @Column(name = "restriction_end_date")
    private LocalDate restrictionEndDate;

    @Column(name = "payment_reference", length = 255)
    private String paymentReference;

    @Column(name = "payment_provider", length = 40)
    private String paymentProvider;

    @Column(name = "provider_receipt", length = 100)
    private String providerReceipt;

    @Column(name = "paid_amount_kes", precision = 19, scale = 2)
    private BigDecimal paidAmountKes;

    @Column(name = "paid_at")
    private Instant paidAt;

    @Column(name = "payment_expires_at")
    private Instant paymentExpiresAt;

    @Column(name = "payment_confirmed_by")
    private UUID paymentConfirmedBy;

    @Column(name = "treasury_transaction_id", length = 255)
    private String treasuryTransactionId;

    @Column(name = "unsigned_transaction_id", length = 128)
    private String unsignedTransactionId;

    @Column(name = "approver_id")
    private UUID approverId;

    @Column(name = "approved_at")
    private Instant approvedAt;

    @Column(name = "executor_id")
    private UUID executorId;

    @Column(name = "execution_started_at")
    private Instant executionStartedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "mint_transaction_id", length = 128)
    private String mintTransactionId;

    @Column(name = "transfer_transaction_id", length = 128)
    private String transferTransactionId;

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "rejection_reason", length = 500)
    private String rejectionReason;

    @Enumerated(EnumType.STRING)
    @Column(name = "status_before_reconciliation", length = 40)
    private MintStatus statusBeforeReconciliation;

    @Column(name = "client_idempotency_key", length = 128)
    private String clientIdempotencyKey;

    @Column(name = "client_request_hash", length = 64)
    private String clientRequestHash;

    @Column(name = "reconciled_by")
    private UUID reconciledBy;

    @Column(name = "reconciled_at")
    private Instant reconciledAt;

    @Version
    @Builder.Default
    @Column(nullable = false)
    private long version = 0L;

    @CreatedDate
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @LastModifiedDate
    @Column(name = "updated_at")
    private Instant updatedAt;
}
