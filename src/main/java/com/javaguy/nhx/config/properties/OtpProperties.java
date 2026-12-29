package com.javaguy.nhx.config.properties;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

@ConfigurationProperties(prefix = "app.otp")
public record OtpProperties(
        Duration expiry,
        int maxAttempts,
        Duration resendCooldown,
        int maxPerHour,
        String hashPepper
) {
    public OtpProperties {
        if (expiry == null) expiry = Duration.ofMinutes(10);
        if (maxAttempts <= 0) maxAttempts = 5;
        if (resendCooldown == null) resendCooldown = Duration.ofSeconds(60);
        if (maxPerHour <= 0) maxPerHour = 5;
        if (hashPepper == null || hashPepper.isBlank()) {
            hashPepper = "local-dev-only-otp-pepper-change-in-production";
        } else if (hashPepper.length() < 32) {
            throw new IllegalArgumentException("app.otp.hash-pepper must be at least 32 characters");
        }
    }
}
