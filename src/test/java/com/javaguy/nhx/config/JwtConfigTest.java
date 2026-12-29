package com.javaguy.nhx.config;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class JwtConfigTest {

    @Test
    void legacyNumericMillisecondValuesBindAsMilliseconds() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("jwt.secret", "a-secret-that-is-definitely-at-least-32-bytes-long")
                .withProperty("jwt.access-token-expiry", "900000")
                .withProperty("jwt.refresh-token-expiry", "604800000");

        JwtConfig config = Binder.get(env).bind("jwt", Bindable.of(JwtConfig.class)).orElseThrow(() -> new IllegalStateException("jwt binding failed"));

        assertThat(config.getAccessTokenExpiry()).isEqualTo(Duration.ofMinutes(15));
        assertThat(config.getRefreshTokenExpiry()).isEqualTo(Duration.ofDays(7));
    }

    @Test
    void durationStringsBindAndDefaultsAreApplied() {
        MockEnvironment env = new MockEnvironment()
                .withProperty("jwt.secret", "a-secret-that-is-definitely-at-least-32-bytes-long")
                .withProperty("jwt.access-token-expiry", "15m")
                .withProperty("jwt.refresh-token-expiry", "7d");

        JwtConfig config = Binder.get(env).bind("jwt", Bindable.of(JwtConfig.class)).orElseThrow(() -> new IllegalStateException("jwt binding failed"));

        assertThat(config.getAccessTokenExpiry()).isEqualTo(Duration.ofMinutes(15));
        assertThat(config.getRefreshTokenExpiry()).isEqualTo(Duration.ofDays(7));
        assertThat(config.isCookieSecure()).isTrue();
        assertThat(config.getCookieSameSite()).isEqualTo("Lax");
        assertThat(config.getAccessCookieName()).isEqualTo("accessToken");
        assertThat(config.getRefreshCookieName()).isEqualTo("refreshToken");
        assertThat(config.getRefreshCookiePath()).isEqualTo("/api/auth");
    }
}
