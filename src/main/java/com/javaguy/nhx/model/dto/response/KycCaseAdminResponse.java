package com.javaguy.nhx.model.dto.response;

import com.javaguy.nhx.model.enums.KycStatus;
import lombok.Builder;

import java.time.Instant;
import java.time.Instant;
import java.util.UUID;

@Builder
public record KycCaseAdminResponse(
        UUID caseId,
        UUID currentSubmissionId,
        UUID userId,
        String fullName,
        String documentType,
        String documentNumberMasked,
        KycStatus status,
        KycStatus submissionStatus,
        Long version,
        UUID reviewerId,
        Instant reviewedAt,
        Instant submittedAt
) {
}
