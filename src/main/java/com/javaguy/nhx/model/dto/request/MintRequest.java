package com.javaguy.nhx.model.dto.request;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

import java.math.BigDecimal;
import java.util.UUID;

@Data
public class MintRequest {

    @NotNull(message = "Amount in KES is required")
    @DecimalMin(value = "1000000.00", message = "Minimum mint amount is 1000000 KES")
    @Digits(integer = 17, fraction = 2, message = "Amount must have at most 17 integer digits and 2 decimal places")
    private BigDecimal amountKes;

    @NotNull(message = "Wallet ID is required")
    private UUID walletId;
}
