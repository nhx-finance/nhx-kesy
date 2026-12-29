package com.javaguy.nhx.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.wallet")
public record WalletProperties(
        Duration challengeTtl,
        String mirrorNodeUrl,
        int maxChallengesPerHour,
        String mirrorNetwork
) {
    @ConstructorBinding
    public WalletProperties {
        if (challengeTtl == null) challengeTtl = Duration.ofMinutes(5);
        if (mirrorNodeUrl == null || mirrorNodeUrl.isBlank()) {
            mirrorNodeUrl = "https://mainnet-public.mirrornode.hedera.com";
        }
        if (maxChallengesPerHour <= 0) maxChallengesPerHour = 10;
    }

    public WalletProperties(Duration challengeTtl, String mirrorNodeUrl, int maxChallengesPerHour) {
        this(challengeTtl, mirrorNodeUrl, maxChallengesPerHour, null);
    }
}
