package com.javaguy.nhx.service.wallet;

import com.hedera.hashgraph.sdk.AccountId;
import com.javaguy.nhx.exception.custom.BadRequestException;

import java.util.Locale;

public final class WalletAddressNormalizer {
    public static final String MAINNET = "hedera-mainnet";
    public static final String TESTNET = "hedera-testnet";

    private WalletAddressNormalizer() {
    }

    public static String normalizeNetwork(String network) {
        if (network == null || network.isBlank()) {
            throw new BadRequestException("Network is required");
        }
        return switch (network.trim().toLowerCase(Locale.ROOT)) {
            case "mainnet", MAINNET -> MAINNET;
            case "testnet", TESTNET -> TESTNET;
            default -> throw new BadRequestException("Unsupported Hedera network");
        };
    }

    public static String normalizeAddress(String walletAddress) {
        if (walletAddress == null || walletAddress.isBlank()) {
            throw new BadRequestException("Wallet address is required");
        }
        String trimmed = walletAddress.trim();
        if (!trimmed.matches("^[0-9]+\\.[0-9]+\\.[0-9]+$") || trimmed.length() > 64) {
            throw new BadRequestException("Wallet address must be a canonical Hedera account ID (shard.realm.num)");
        }
        try {
            AccountId accountId = AccountId.fromString(trimmed);
            if (accountId.num <= 0 || accountId.shard < 0 || accountId.realm < 0) {
                throw new BadRequestException("Wallet account ID must have non-negative shard/realm and positive num");
            }
            return accountId.toString();
        } catch (BadRequestException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BadRequestException("Invalid Hedera account ID", e);
        }
    }
}
