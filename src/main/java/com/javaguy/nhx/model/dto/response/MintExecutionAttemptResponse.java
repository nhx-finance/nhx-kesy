package com.javaguy.nhx.model.dto.response;

import com.javaguy.nhx.model.entity.MintExecutionAttempt;
import com.javaguy.nhx.model.enums.ExecutionAttemptStatus;
import com.javaguy.nhx.model.enums.MintStep;

import java.time.Instant;
import java.util.UUID;

public record MintExecutionAttemptResponse(
        UUID id,
        UUID mintId,
        MintStep step,
        String idempotencyKey,
        String requestHash,
        ExecutionAttemptStatus status,
        int attemptCount,
        String transactionId,
        String responseBody,
        String lastError,
        Instant nextPollAt,
        Instant lastPolledAt,
        Instant startedAt,
        Instant updatedAt,
        Long version) {

    public static MintExecutionAttemptResponse from(MintExecutionAttempt attempt) {
        return new MintExecutionAttemptResponse(
                attempt.getId(),
                attempt.getMint() != null ? attempt.getMint().getId() : null,
                attempt.getStep(),
                attempt.getIdempotencyKey(),
                attempt.getRequestHash(),
                attempt.getStatus(),
                attempt.getAttemptCount(),
                attempt.getTransactionId(),
                truncate(attempt.getResponseBody(), 2000),
                truncate(attempt.getLastError(), 500),
                attempt.getNextPollAt(),
                attempt.getLastPolledAt(),
                attempt.getStartedAt(),
                attempt.getUpdatedAt(),
                attempt.getVersion());
    }

    private static String truncate(String value, int max) {
        return value != null && value.length() > max ? value.substring(0, max) : value;
    }
}
