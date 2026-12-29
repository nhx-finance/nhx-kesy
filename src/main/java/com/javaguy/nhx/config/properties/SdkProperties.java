package com.javaguy.nhx.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "sdk")
public record SdkProperties(
        String url,
        String sdkApiKey,
        Duration connectTimeout,
        Duration readTimeout,
        String statusPath,
        boolean idempotencyGuaranteed
) {
    public SdkProperties {
        if (url == null || url.isBlank()) url = "http://localhost:8081";
        if (sdkApiKey == null) sdkApiKey = "";
        if (connectTimeout == null) connectTimeout = Duration.ofSeconds(5);
        if (readTimeout == null) readTimeout = Duration.ofSeconds(20);
        if (statusPath == null || statusPath.isBlank()) statusPath = "/api/operations/{key}";
    }
}
