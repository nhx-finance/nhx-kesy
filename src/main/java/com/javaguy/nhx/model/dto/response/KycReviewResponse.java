package com.javaguy.nhx.model.dto.response;

import com.javaguy.nhx.model.enums.KycStatus;
import lombok.Builder;

import java.time.Instant;
import java.util.UUID;

@Builder
public record KycReviewResponse(
        UUID caseId,
        UUID submissionId,
        KycStatus status,
        long version,
        Instant reviewedAt
) {
}
