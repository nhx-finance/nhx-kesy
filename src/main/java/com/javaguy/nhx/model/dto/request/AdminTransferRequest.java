package com.javaguy.nhx.model.dto.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;

public record AdminTransferRequest(
        @JsonProperty("amount") @NotBlank String amount,
        @JsonProperty("targetAccountId") @NotBlank String targetAccountId) {
}
