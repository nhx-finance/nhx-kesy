package com.javaguy.nhx.model.dto.request;

import jakarta.validation.constraints.PositiveOrZero;

public record ExecuteMintRequest(
        @PositiveOrZero Long expectedVersion) {
}
