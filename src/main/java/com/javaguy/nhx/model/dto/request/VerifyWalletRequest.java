package com.javaguy.nhx.model.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.UUID;

public record VerifyWalletRequest(
        @NotNull
        @Schema(description = "Identifier returned by POST /api/wallet/challenge")
        UUID challengeId,

        @NotBlank
        @Size(max = 512)
        @Schema(description = "Wallet signature encoded as hex, standard Base64, or URL-safe Base64. ECDSA may be raw r||s (64 bytes) or DER.")
        String signature,

        @NotBlank
        @Size(max = 256)
        @Schema(description = "Signer public key as DER or raw hex (ED25519 or ECDSA secp256k1)")
        String publicKey
) {}
