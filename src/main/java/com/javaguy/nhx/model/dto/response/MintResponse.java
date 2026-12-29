package com.javaguy.nhx.model.dto.response;

import com.javaguy.nhx.model.enums.MintStatus;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Data
@Builder
public class MintResponse {
    private UUID requestId;
    private MintStatus status;
    private BigDecimal amountKes;
    private String paymentReference;
    private Instant paymentExpiresAt;
    private String transactionId;
}
