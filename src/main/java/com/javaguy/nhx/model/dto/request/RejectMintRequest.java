package com.javaguy.nhx.model.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

public record RejectMintRequest(
        @NotBlank @Size(max = 500) String reason,
        @PositiveOrZero Long expectedVersion) {
}
