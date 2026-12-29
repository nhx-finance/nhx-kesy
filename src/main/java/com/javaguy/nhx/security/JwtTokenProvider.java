package com.javaguy.nhx.security;

import com.javaguy.nhx.config.JwtConfig;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.MalformedJwtException;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseCookie;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.HexFormat;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
public class JwtTokenProvider {

    private static final String TOKEN_TYPE_CLAIM = "token_type";
    private static final String ACCESS_TOKEN_TYPE = "access";
    private static final String TOKEN_VERSION_CLAIM = "ver";

    private final JwtConfig jwtConfig;
    private final SecureRandom secureRandom = new SecureRandom();
    private Key key;

    @PostConstruct
    public void init() {
        String secret = jwtConfig.getSecret();
        byte[] keyBytes = secret != null ? secret.getBytes(StandardCharsets.UTF_8) : new byte[0];
        if (keyBytes.length < 32) {
            throw new IllegalStateException("JWT secret must be at least 32 bytes");
        }
        this.key = Keys.hmacShaKeyFor(keyBytes);
    }

    public String generateToken(Authentication authentication) {
        UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();
        return generateToken(userPrincipal.getId(), userPrincipal.getTokenVersion());
    }

    public String generateToken(UUID userId) {
        return generateToken(userId, 0L);
    }

    public String generateToken(UUID userId, long tokenVersion) {
        Instant now = Instant.now();
        Instant expiry = now.plus(jwtConfig.getAccessTokenExpiry());

        return Jwts.builder()
                .setSubject(userId.toString())
                .setId(UUID.randomUUID().toString())
                .claim(TOKEN_TYPE_CLAIM, ACCESS_TOKEN_TYPE)
                .claim(TOKEN_VERSION_CLAIM, tokenVersion)
                .setIssuedAt(Date.from(now))
                .setExpiration(Date.from(expiry))
                .signWith(signingKey(), SignatureAlgorithm.HS256)
                .compact();
    }

    public String generateRefreshToken() {
        byte[] randomBytes = new byte[32];
        secureRandom.nextBytes(randomBytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);
    }

    public Claims parseAccessToken(String token) {
        Claims claims = Jwts.parserBuilder()
                .setSigningKey(signingKey())
                .build()
                .parseClaimsJws(token)
                .getBody();
        if (!ACCESS_TOKEN_TYPE.equals(claims.get(TOKEN_TYPE_CLAIM, String.class))) {
            throw new MalformedJwtException("Invalid access token type");
        }
        return claims;
    }

    public UUID getUserIdFromJWT(String token) {
        return UUID.fromString(parseAccessToken(token).getSubject());
    }

    public boolean validateToken(String authToken) {
        try {
            parseAccessToken(authToken);
            return true;
        } catch (JwtException | IllegalArgumentException ex) {
            log.debug("Rejected JWT token: {}", ex.getClass().getSimpleName());
            return false;
        }
    }

    public Date getExpiryDateFromToken(String token) {
        return parseAccessToken(token).getExpiration();
    }

    public ResponseCookie generateJwtCookie(String jwt) {
        return ResponseCookie.from(jwtConfig.getAccessCookieName(), jwt)
                .httpOnly(true)
                .secure(jwtConfig.isCookieSecure())
                .sameSite(jwtConfig.getCookieSameSite())
                .path("/")
                .maxAge(jwtConfig.getAccessTokenExpiry().toSeconds())
                .build();
    }

    public ResponseCookie generateJwtRefreshCookie(String refreshToken) {
        return ResponseCookie.from(jwtConfig.getRefreshCookieName(), refreshToken)
                .httpOnly(true)
                .secure(jwtConfig.isCookieSecure())
                .sameSite(jwtConfig.getCookieSameSite())
                .path(jwtConfig.getRefreshCookiePath())
                .maxAge(jwtConfig.getRefreshTokenExpiry().toSeconds())
                .build();
    }

    public String getJwtRefreshCookieName() {
        return jwtConfig.getRefreshCookieName();
    }

    public String getAccessCookieName() {
        return jwtConfig.getAccessCookieName();
    }

    public ResponseCookie getCleanJwtCookie() {
        return ResponseCookie.from(jwtConfig.getAccessCookieName(), "")
                .httpOnly(true)
                .secure(jwtConfig.isCookieSecure())
                .sameSite(jwtConfig.getCookieSameSite())
                .path("/")
                .maxAge(Duration.ZERO)
                .build();
    }

    public ResponseCookie getCleanJwtRefreshCookie() {
        return ResponseCookie.from(jwtConfig.getRefreshCookieName(), "")
                .httpOnly(true)
                .secure(jwtConfig.isCookieSecure())
                .sameSite(jwtConfig.getCookieSameSite())
                .path(jwtConfig.getRefreshCookiePath())
                .maxAge(Duration.ZERO)
                .build();
    }

    public static String hashToken(String rawToken) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(rawToken.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 digest unavailable", ex);
        }
    }

    private Key signingKey() {
        if (key == null) {
            init();
        }
        return key;
    }
}
