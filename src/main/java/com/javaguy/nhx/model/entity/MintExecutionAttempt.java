package com.javaguy.nhx.model.entity;

import com.javaguy.nhx.model.enums.ExecutionAttemptStatus;
import com.javaguy.nhx.model.enums.MintStep;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "mint_execution_attempts")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class MintExecutionAttempt {

    @Id
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "mint_id", nullable = false)
    private Mint mint;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 16)
    private MintStep step;

    @Column(name = "idempotency_key", length = 128, nullable = false, unique = true)
    private String idempotencyKey;

    @Column(name = "request_hash", length = 64, nullable = false)
    private String requestHash;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 24)
    private ExecutionAttemptStatus status;

    @Builder.Default
    @Column(name = "attempt_count", nullable = false)
    private int attemptCount = 0;

    @Column(name = "transaction_id", length = 128)
    private String transactionId;

    @Column(name = "response_body", length = 2000)
    private String responseBody;

    @Column(name = "last_error", length = 500)
    private String lastError;

    @Column(name = "next_poll_at")
    private Instant nextPollAt;

    @Column(name = "last_polled_at")
    private Instant lastPolledAt;

    @Column(name = "started_at", nullable = false)
    private Instant startedAt;

    @Column(name = "updated_at")
    private Instant updatedAt;

    @Version
    @Builder.Default
    @Column(nullable = false)
    private long version = 0L;
}
