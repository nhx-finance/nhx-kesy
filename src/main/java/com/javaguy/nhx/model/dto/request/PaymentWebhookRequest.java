package com.javaguy.nhx.model.dto.request;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@JsonIgnoreProperties(ignoreUnknown = true)
public record PaymentWebhookRequest(
        UUID mintId,
        @NotBlank @Size(max = 100) String paymentReference,
        String providerReceipt,
        BigDecimal paidAmountKes,
        Instant paidAt) {
}
