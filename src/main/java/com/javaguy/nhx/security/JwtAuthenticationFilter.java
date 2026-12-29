package com.javaguy.nhx.security;

import com.javaguy.nhx.repository.RevokedAccessTokenRepository;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.UUID;

@Component
@RequiredArgsConstructor
@Slf4j
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    private final JwtTokenProvider tokenProvider;
    private final CustomUserDetailsService customUserDetailsService;
    private final RevokedAccessTokenRepository revokedAccessTokenRepository;

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String jwt = getJwtFromRequest(request);

        if (StringUtils.hasText(jwt)) {
            authenticate(jwt, request);
        }

        filterChain.doFilter(request, response);
    }

    private void authenticate(String jwt, HttpServletRequest request) {
        try {
            Claims claims = tokenProvider.parseAccessToken(jwt);
            String subject = claims.getSubject();
            if (!StringUtils.hasText(subject)) {
                reject("missing subject");
                return;
            }

            UUID userId = UUID.fromString(subject);
            UserPrincipal userDetails = customUserDetailsService.loadUserById(userId);
            if (userDetails == null || !userDetails.isEnabled()) {
                reject("account disabled or unavailable");
                return;
            }

            Long tokenVersion = tokenVersion(claims);
            if (tokenVersion == null || tokenVersion != userDetails.getTokenVersion()) {
                reject("token version mismatch");
                return;
            }

            String jti = claims.getId();
            if (StringUtils.hasText(jti) && revokedAccessTokenRepository.existsByJti(jti)) {
                reject("token revoked");
                return;
            }

            UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                    userDetails, null, userDetails.getAuthorities());
            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
            SecurityContextHolder.getContext().setAuthentication(authentication);
        } catch (JwtException | IllegalArgumentException ex) {
            reject(ex.getClass().getSimpleName());
        } catch (UsernameNotFoundException ex) {
            reject("user not found");
        } catch (Exception ex) {
            reject(ex.getClass().getSimpleName());
        }
    }

    private void reject(String reason) {
        SecurityContextHolder.clearContext();
        log.debug("JWT authentication not established: {}", reason);
    }

    private Long tokenVersion(Claims claims) {
        Object value = claims.get("ver");
        return value instanceof Number number ? number.longValue() : null;
    }

    private String getJwtFromRequest(HttpServletRequest request) {
        String bearerToken = request.getHeader("Authorization");
        if (StringUtils.hasText(bearerToken) && bearerToken.startsWith("Bearer ")) {
            String token = bearerToken.substring(7).trim();
            return token.isEmpty() ? null : token;
        }

        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            String cookieName = tokenProvider.getAccessCookieName();
            if (!StringUtils.hasText(cookieName)) {
                cookieName = "accessToken";
            }
            for (Cookie cookie : cookies) {
                if (cookie != null && cookieName.equals(cookie.getName())) {
                    return cookie.getValue();
                }
            }
        }
        return null;
    }
}
