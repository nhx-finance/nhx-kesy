package com.javaguy.nhx.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigDecimal;
import java.time.Duration;

@ConfigurationProperties(prefix = "app.mint")
public record MintProperties(
        BigDecimal minimumAmountKes,
        BigDecimal kesToTokenRate,
        String network,
        Duration paymentWindow,
        Duration unknownOutcomeTimeout,
        boolean reconciliationEnabled,
        Duration reconciliationInterval,
        String paymentWebhookSecret
) {
    public MintProperties {
        if (minimumAmountKes == null) minimumAmountKes = new BigDecimal("1000000.00");
        if (kesToTokenRate == null || kesToTokenRate.signum() <= 0) kesToTokenRate = BigDecimal.ONE;
        if (network == null || network.isBlank()) network = "hedera-mainnet";
        if (paymentWindow == null) paymentWindow = Duration.ofHours(24);
        if (unknownOutcomeTimeout == null) unknownOutcomeTimeout = Duration.ofMinutes(15);
        if (reconciliationInterval == null) reconciliationInterval = Duration.ofSeconds(30);
        if (paymentWebhookSecret == null) paymentWebhookSecret = "";
    }
}
