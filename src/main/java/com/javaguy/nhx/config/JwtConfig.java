package com.javaguy.nhx.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.convert.DurationUnit;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.time.temporal.ChronoUnit;

@Configuration
@ConfigurationProperties(prefix = "jwt")
@Getter
@Setter
public class JwtConfig {

    private String secret;

    @DurationUnit(ChronoUnit.MILLIS)
    private Duration accessTokenExpiry = Duration.ofMinutes(15);

    @DurationUnit(ChronoUnit.MILLIS)
    private Duration refreshTokenExpiry = Duration.ofDays(7);

    private boolean cookieSecure = true;

    private String cookieSameSite = "Lax";

    private String accessCookieName = "accessToken";

    private String refreshCookieName = "refreshToken";

    private String refreshCookiePath = "/api/auth";
}
