package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.exception.custom.InvalidMintAmountException;
import com.javaguy.nhx.exception.custom.WalletMismatchException;
import com.javaguy.nhx.exception.custom.WalletNotVerifiedException;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.model.enums.WalletStatus;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

final class MintConventions {

    private MintConventions() {
    }

    static String normalizeNetwork(String network) {
        if (network == null) {
            return "";
        }
        String normalized = network.trim().toLowerCase(Locale.ROOT).replace('_', '-');
        if (normalized.equals("testnet")) {
            return "hedera-testnet";
        }
        if (normalized.equals("mainnet")) {
            return "hedera-mainnet";
        }
        return normalized;
    }

    static void verifyWallet(Wallet wallet, UUID expectedOwnerId, String expectedNetwork) {
        if (wallet == null || wallet.getUser() == null
                || !expectedOwnerId.equals(wallet.getUser().getId())) {
            throw new WalletMismatchException("Wallet does not belong to the mint request owner");
        }
        if (!wallet.isVerified() || wallet.getStatus() != WalletStatus.ACTIVE) {
            throw new WalletNotVerifiedException("Wallet must be verified and ACTIVE");
        }
        if (!normalizeNetwork(wallet.getNetwork()).equals(normalizeNetwork(expectedNetwork))) {
            throw new WalletMismatchException("Wallet network does not match mint network");
        }
        if (wallet.getWalletAddress() == null || wallet.getWalletAddress().isBlank()) {
            throw new WalletNotVerifiedException("Wallet address is missing");
        }
    }

    static BigDecimal validateAndScaleMintAmount(BigDecimal amount, BigDecimal minimum, BigDecimal rate) {
        if (amount == null) {
            throw new InvalidMintAmountException("Mint amount is required");
        }
        BigDecimal scaled;
        try {
            scaled = amount.setScale(2, RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            throw new InvalidMintAmountException("Mint amount cannot exceed 2 decimal places");
        }
        if (scaled.signum() <= 0) {
            throw new InvalidMintAmountException("Mint amount must be strictly positive");
        }
        if (scaled.precision() - scaled.scale() > 17) {
            throw new InvalidMintAmountException("Mint amount exceeds supported precision");
        }
        if (scaled.compareTo(minimum) < 0) {
            throw new InvalidMintAmountException("Mint amount must be at least " + minimum.toPlainString() + " KES");
        }
        try {
            BigDecimal tokens = scaled.multiply(rate).setScale(8, RoundingMode.UNNECESSARY);
            if (tokens.signum() < 0 || tokens.precision() - tokens.scale() > 11) {
                throw new InvalidMintAmountException("Token amount exceeds supported precision");
            }
            return tokens;
        } catch (ArithmeticException e) {
            throw new InvalidMintAmountException("Token amount exceeds supported precision (scale 8)");
        }
    }

    static BigDecimal scaleKesOrNull(BigDecimal amount) {
        if (amount == null || amount.signum() < 0) {
            return null;
        }
        try {
            BigDecimal scaled = amount.setScale(2, RoundingMode.UNNECESSARY);
            return scaled.precision() - scaled.scale() <= 17 ? scaled : null;
        } catch (ArithmeticException e) {
            return null;
        }
    }

    static String formatAmount(BigDecimal value) {
        return value.stripTrailingZeros().toPlainString();
    }

    static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }

    static Map<String, Object> mintNotificationVars(Mint mint, String status, String transactionId, String notes) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("status", status);
        vars.put("amount", mint.getAmountKes() != null ? mint.getAmountKes().toPlainString() : null);
        vars.put("walletAddress", mint.getWallet() != null ? mint.getWallet().getWalletAddress() : null);
        vars.put("requestId", mint.getId() != null ? mint.getId().toString() : null);
        vars.put("transactionId", transactionId);
        vars.put("notes", notes);
        if (mint.getUser() != null && mint.getUser().getFirstName() != null) {
            vars.put("firstName", mint.getUser().getFirstName());
        }
        if (mint.getPaymentReference() != null) {
            vars.put("paymentReference", mint.getPaymentReference());
        }
        if (mint.getRestrictionEndDate() != null) {
            vars.put("restrictionEndDate", mint.getRestrictionEndDate().toString());
        }
        return vars;
    }
}
