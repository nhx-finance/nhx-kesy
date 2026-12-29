package com.javaguy.nhx.model.dto.request;

import com.javaguy.nhx.model.enums.KycStatus;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class UpdateKycStatusRequest {
    @NotNull(message = "status is required")
    private KycStatus status;

    @Size(max = 2000, message = "rejectionReason must be at most 2000 characters")
    private String rejectionReason;

    @Size(max = 4000, message = "reviewerNotes must be at most 4000 characters")
    private String reviewerNotes;

    @PositiveOrZero(message = "expectedVersion must be zero or positive")
    private Long expectedVersion;
}
