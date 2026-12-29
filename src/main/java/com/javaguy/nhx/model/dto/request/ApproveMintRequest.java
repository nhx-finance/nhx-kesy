package com.javaguy.nhx.model.dto.request;

import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

public record ApproveMintRequest(
        @Size(max = 1000) String notes,
        @PositiveOrZero Long expectedVersion) {
}
