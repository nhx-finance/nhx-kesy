package com.javaguy.nhx.model.dto.response;

import java.time.Instant;
import java.util.UUID;

public record WalletChallengeResponse(
        UUID challengeId,
        String walletAddress,
        String network,
        String message,
        Instant expiresAt
) {}
