package com.javaguy.nhx.model.dto.request;

import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;

public record ConfirmMintPaymentRequest(
        @NotBlank @Size(max = 100) String paymentReference,
        @NotBlank @Size(max = 100) String providerReceipt,
        @NotNull @Digits(integer = 17, fraction = 2) BigDecimal paidAmountKes,
        Instant paidAt) {
}
