package com.javaguy.nhx.model.dto.response;

import com.javaguy.nhx.model.enums.MintStatus;
import lombok.Builder;
import lombok.Data;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

@Data
@Builder
public class MintStatusResponse {
    private UUID requestId;
    private MintStatus status;
    private BigDecimal tokensMinted;
    private Instant dateInitiated;
    private Instant dateCompleted;
    private String paymentReference;
    private Instant paymentExpiresAt;
    private Long version;
}
