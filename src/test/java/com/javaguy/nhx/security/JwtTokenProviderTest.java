package com.javaguy.nhx.security;

import com.javaguy.nhx.config.JwtConfig;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.time.Duration;
import java.util.Date;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JwtTokenProviderTest {

    private JwtConfig config;
    private JwtTokenProvider provider;
    private UUID userId;

    @BeforeEach
    void setUp() {
        config = new JwtConfig();
        config.setSecret("mySecretKeyThatIsLongEnoughForHS256SignatureAlgorithm1234567890");
        config.setAccessTokenExpiry(Duration.ofMinutes(15));
        config.setRefreshTokenExpiry(Duration.ofDays(7));
        config.setCookieSecure(true);
        config.setCookieSameSite("Lax");
        provider = new JwtTokenProvider(config);
        provider.init();
        userId = UUID.randomUUID();
    }

    @Test
    void accessTokenContainsSubjectJtiTypeAndTokenVersion() {
        String token = provider.generateToken(userId, 4L);

        Claims claims = provider.parseAccessToken(token);
        assertThat(claims.getSubject()).isEqualTo(userId.toString());
        assertThat(claims.getId()).isNotBlank();
        assertThat(claims.get("token_type", String.class)).isEqualTo("access");
        assertThat(((Number) claims.get("ver")).longValue()).isEqualTo(4L);
        assertThat(provider.validateToken(token)).isTrue();
        assertThat(provider.getUserIdFromJWT(token)).isEqualTo(userId);
        assertThat(provider.getExpiryDateFromToken(token).getTime())
                .isBetween(System.currentTimeMillis() + Duration.ofMinutes(14).toMillis(),
                        System.currentTimeMillis() + Duration.ofMinutes(16).toMillis());
    }

    @Test
    void authenticationTokenUsesPrincipalTokenVersion() {
        UserPrincipal principal = new UserPrincipal(userId, "u@example.com", "pw", java.util.List.of(), true, 9L);
        String token = provider.generateToken(
                new UsernamePasswordAuthenticationToken(principal, null, principal.getAuthorities()));

        assertThat(((Number) provider.parseAccessToken(token).get("ver")).longValue()).isEqualTo(9L);
    }

    @Test
    void generateTokenWithoutVersionDelegatesToVersionZero() {
        String token = provider.generateToken(userId);
        assertThat(((Number) provider.parseAccessToken(token).get("ver")).longValue()).isZero();
    }

    @Test
    void refreshTokenIsOpaqueBase64UrlRandomNotJwt() {
        String refresh = provider.generateRefreshToken();

        assertThat(refresh).hasSize(43).doesNotContain("=").doesNotContain(".");
        assertThat(provider.generateRefreshToken()).isNotEqualTo(refresh);
        assertThat(provider.validateToken(refresh)).isFalse();
        assertThatThrownBy(() -> provider.parseAccessToken(refresh)).isInstanceOf(RuntimeException.class);

        String hash = JwtTokenProvider.hashToken(refresh);
        assertThat(hash).hasSize(64).matches("[0-9a-f]{64}");
        assertThat(JwtTokenProvider.hashToken(refresh)).isEqualTo(hash);
    }

    @Test
    void nonAccessJwtAndExpiredAccessTokensAreRejected() {
        Key key = Keys.hmacShaKeyFor(config.getSecret().getBytes(StandardCharsets.UTF_8));
        String refreshLikeJwt = Jwts.builder()
                .setSubject(userId.toString())
                .claim("token_type", "refresh")
                .setExpiration(new Date(System.currentTimeMillis() + 60_000))
                .signWith(key, SignatureAlgorithm.HS256)
                .compact();
        assertThat(provider.validateToken(refreshLikeJwt)).isFalse();
        assertThatThrownBy(() -> provider.parseAccessToken(refreshLikeJwt)).isInstanceOf(RuntimeException.class);

        config.setAccessTokenExpiry(Duration.ofSeconds(-10));
        String expired = provider.generateToken(userId, 0L);
        assertThat(provider.validateToken(expired)).isFalse();
    }

    @Test
    void shortSecretIsRejected() {
        JwtConfig bad = new JwtConfig();
        bad.setSecret("too-short");
        JwtTokenProvider badProvider = new JwtTokenProvider(bad);
        assertThatThrownBy(badProvider::init).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void cookiesRespectFlagsPathsAndDurationMaxAgesInSeconds() {
        ResponseCookie access = provider.generateJwtCookie("access-value");
        assertThat(access.getName()).isEqualTo("accessToken");
        assertThat(access.isHttpOnly()).isTrue();
        assertThat(access.isSecure()).isTrue();
        assertThat(access.getSameSite()).isEqualTo("Lax");
        assertThat(access.getPath()).isEqualTo("/");
        assertThat(access.getMaxAge()).isEqualTo(Duration.ofMinutes(15));

        ResponseCookie refresh = provider.generateJwtRefreshCookie("refresh-value");
        assertThat(refresh.getName()).isEqualTo("refreshToken");
        assertThat(refresh.isHttpOnly()).isTrue();
        assertThat(refresh.isSecure()).isTrue();
        assertThat(refresh.getSameSite()).isEqualTo("Lax");
        assertThat(refresh.getPath()).isEqualTo("/api/auth");
        assertThat(refresh.getMaxAge()).isEqualTo(Duration.ofDays(7));
        assertThat(refresh.getMaxAge().toSeconds()).isEqualTo(604_800L);

        config.setCookieSecure(false);
        assertThat(provider.generateJwtCookie("a").isSecure()).isFalse();
        assertThat(provider.generateJwtRefreshCookie("r").isSecure()).isFalse();

        assertThat(provider.getCleanJwtCookie().getPath()).isEqualTo("/");
        assertThat(provider.getCleanJwtCookie().getMaxAge()).isEqualTo(Duration.ZERO);
        assertThat(provider.getCleanJwtRefreshCookie().getPath()).isEqualTo("/api/auth");
        assertThat(provider.getCleanJwtRefreshCookie().getMaxAge()).isEqualTo(Duration.ZERO);
        assertThat(provider.getJwtRefreshCookieName()).isEqualTo("refreshToken");
        assertThat(provider.getAccessCookieName()).isEqualTo("accessToken");
    }
}
