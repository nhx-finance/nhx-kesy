package com.javaguy.nhx.model.dto.request;

import com.javaguy.nhx.model.enums.MintStatus;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;

public record ReconcileMintRequest(
        @NotNull MintStatus targetStatus,
        @PositiveOrZero Long expectedVersion,
        @NotBlank @Size(max = 500) String reason,
        @Positive @Digits(integer = 11, fraction = 8) BigDecimal tokensMinted) {

    public ReconcileMintRequest(MintStatus targetStatus, Long expectedVersion, String reason) {
        this(targetStatus, expectedVersion, reason, null);
    }
}
