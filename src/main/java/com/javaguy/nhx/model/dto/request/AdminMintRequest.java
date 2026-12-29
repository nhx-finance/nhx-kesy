package com.javaguy.nhx.model.dto.request;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;

public record AdminMintRequest(
        @JsonProperty("amount") @NotBlank String amount) {
}
