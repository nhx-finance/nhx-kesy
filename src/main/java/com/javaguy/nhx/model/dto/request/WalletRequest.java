package com.javaguy.nhx.model.dto.request;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record WalletRequest(
    @NotBlank
    @Size(max = 64)
    @Schema(description = "Canonical Hedera account ID in shard.realm.num format (no checksum or 0x alias)", example = "0.0.12345")
    String walletAddress,

    @NotBlank
    @Size(max = 40)
    @Schema(description = "Hedera network: mainnet, hedera-mainnet, testnet, or hedera-testnet", example = "hedera-testnet")
    String network
) {}
