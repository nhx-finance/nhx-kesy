package com.javaguy.nhx.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.kyc")
public record KycProperties(
        Long maxFileSizeBytes,
        Integer minImageDimension,
        Integer maxImageDimension,
        Long maxImagePixels,
        Duration downloadUrlTtl,
        boolean allowUnscanned
) {
    @ConstructorBinding
    public KycProperties {
        if (maxFileSizeBytes == null || maxFileSizeBytes <= 0) {
            maxFileSizeBytes = 10L * 1024 * 1024;
        }
        if (minImageDimension == null || minImageDimension <= 0) {
            minImageDimension = 50;
        }
        if (maxImageDimension == null || maxImageDimension <= 0) {
            maxImageDimension = 12_000;
        }
        if (maxImagePixels == null || maxImagePixels <= 0) {
            maxImagePixels = 40_000_000L;
        }
        if (downloadUrlTtl == null || downloadUrlTtl.isZero() || downloadUrlTtl.isNegative()) {
            downloadUrlTtl = Duration.ofMinutes(2);
        }
    }

    public KycProperties(Long maxFileSizeBytes, Integer minImageDimension, Integer maxImageDimension,
                         Long maxImagePixels, Duration downloadUrlTtl) {
        this(maxFileSizeBytes, minImageDimension, maxImageDimension, maxImagePixels, downloadUrlTtl, false);
    }
}
