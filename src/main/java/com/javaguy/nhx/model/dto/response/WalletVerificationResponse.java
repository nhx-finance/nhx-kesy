package com.javaguy.nhx.model.dto.response;

import com.javaguy.nhx.model.enums.WalletStatus;

import java.time.Instant;
import java.util.UUID;

public record WalletVerificationResponse(
        UUID walletId,
        String walletAddress,
        String network,
        WalletStatus status,
        Instant verifiedAt,
        boolean verified
) {}
