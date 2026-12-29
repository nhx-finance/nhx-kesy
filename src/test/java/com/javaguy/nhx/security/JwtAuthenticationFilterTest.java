package com.javaguy.nhx.security;

import com.javaguy.nhx.repository.RevokedAccessTokenRepository;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.MalformedJwtException;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

    @Mock
    private JwtTokenProvider tokenProvider;
    @Mock
    private CustomUserDetailsService customUserDetailsService;
    @Mock
    private RevokedAccessTokenRepository revokedAccessTokenRepository;
    @Mock
    private HttpServletRequest request;
    @Mock
    private HttpServletResponse response;
    @Mock
    private FilterChain filterChain;
    @Mock
    private Claims claims;

    private JwtAuthenticationFilter filter;
    private UUID userId;
    private final String token = "header.payload.signature";

    @BeforeEach
    void setUp() {
        filter = new JwtAuthenticationFilter(tokenProvider, customUserDetailsService, revokedAccessTokenRepository);
        userId = UUID.randomUUID();
        SecurityContextHolder.clearContext();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void validBearerTokenAuthenticatesOnceParse() throws ServletException, IOException {
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(tokenProvider.parseAccessToken(token)).thenReturn(claims);
        when(claims.getSubject()).thenReturn(userId.toString());
        when(claims.getId()).thenReturn("jti-1");
        when(claims.get("ver")).thenReturn(3L);
        UserPrincipal principal = new UserPrincipal(userId, "a@b.c", "pw", List.of(), true, 3L);
        when(customUserDetailsService.loadUserById(userId)).thenReturn(principal);
        when(revokedAccessTokenRepository.existsByJti("jti-1")).thenReturn(false);

        filter.doFilterInternal(request, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        assertThat(SecurityContextHolder.getContext().getAuthentication().getPrincipal()).isEqualTo(principal);
        verify(tokenProvider, times(1)).parseAccessToken(token);
        verify(tokenProvider, never()).validateToken(anyString());
        verify(tokenProvider, never()).getUserIdFromJWT(anyString());
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void acceptsAccessCookieWhenBearerAbsentAndGuardsNullCookies() throws ServletException, IOException {
        when(request.getHeader("Authorization")).thenReturn(null);
        when(tokenProvider.getAccessCookieName()).thenReturn("accessToken");
        when(request.getCookies()).thenReturn(new Cookie[]{new Cookie("accessToken", token)});
        when(tokenProvider.parseAccessToken(token)).thenReturn(claims);
        when(claims.getSubject()).thenReturn(userId.toString());
        when(claims.getId()).thenReturn("jti-2");
        when(claims.get("ver")).thenReturn(0L);
        when(customUserDetailsService.loadUserById(userId))
                .thenReturn(new UserPrincipal(userId, "a@b.c", "pw", List.of(), true, 0L));

        filter.doFilterInternal(request, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNotNull();
        verify(tokenProvider).parseAccessToken(token);

        SecurityContextHolder.clearContext();
        reset(request, tokenProvider);
        when(request.getHeader("Authorization")).thenReturn(null);
        when(request.getCookies()).thenReturn(null);
        filter.doFilterInternal(request, response, filterChain);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(tokenProvider, never()).parseAccessToken(anyString());
    }

    @Test
    void bearerHeaderTakesPrecedenceOverCookie() throws ServletException, IOException {
        String bearerToken = "bearer.jwt.value";
        when(request.getHeader("Authorization")).thenReturn("Bearer " + bearerToken);
        when(tokenProvider.parseAccessToken(bearerToken)).thenReturn(claims);
        when(claims.getSubject()).thenReturn(userId.toString());
        when(claims.getId()).thenReturn("jti-b");
        when(claims.get("ver")).thenReturn(1L);
        when(customUserDetailsService.loadUserById(userId))
                .thenReturn(new UserPrincipal(userId, "a@b.c", "pw", List.of(), true, 1L));

        filter.doFilterInternal(request, response, filterChain);

        verify(tokenProvider).parseAccessToken(bearerToken);
        verify(tokenProvider, never()).parseAccessToken("cookie-token");
        verify(tokenProvider, never()).getAccessCookieName();
    }

    @Test
    void rejectsDisabledUserAndClearsExistingContext() throws ServletException, IOException {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("prior", null));
        stubToken(1L);
        when(customUserDetailsService.loadUserById(userId))
                .thenReturn(new UserPrincipal(userId, "a@b.c", "pw", List.of(), false, 1L));

        filter.doFilterInternal(request, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(revokedAccessTokenRepository, never()).existsByJti(anyString());
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void rejectsMismatchedTokenVersion() throws ServletException, IOException {
        stubToken(2L);
        when(customUserDetailsService.loadUserById(userId))
                .thenReturn(new UserPrincipal(userId, "a@b.c", "pw", List.of(), true, 1L));

        filter.doFilterInternal(request, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void rejectsRevokedJti() throws ServletException, IOException {
        stubToken(1L);
        when(customUserDetailsService.loadUserById(userId))
                .thenReturn(new UserPrincipal(userId, "a@b.c", "pw", List.of(), true, 1L));
        when(revokedAccessTokenRepository.existsByJti("jti-1")).thenReturn(true);

        filter.doFilterInternal(request, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void rejectsWrongTokenTypeOrExpiredTokenWithoutLoadingUser() throws ServletException, IOException {
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(tokenProvider.parseAccessToken(token))
                .thenThrow(new MalformedJwtException("Invalid access token type"))
                .thenThrow(mock(ExpiredJwtException.class));

        assertThatCode(() -> filter.doFilterInternal(request, response, filterChain)).doesNotThrowAnyException();
        filter.doFilterInternal(request, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verifyNoInteractions(customUserDetailsService);
        verify(filterChain, times(2)).doFilter(request, response);
    }

    @Test
    void missingUserLeavesContextUnauthenticated() throws ServletException, IOException {
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(tokenProvider.parseAccessToken(token)).thenReturn(claims);
        when(claims.getSubject()).thenReturn(userId.toString());
        when(customUserDetailsService.loadUserById(userId)).thenThrow(new UsernameNotFoundException("missing"));

        filter.doFilterInternal(request, response, filterChain);

        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void missingVersionClaimIsRejected() throws Exception {
        String legacyToken = "legacy-token";
        UserPrincipal principal = mock(UserPrincipal.class);
        when(request.getHeader("Authorization")).thenReturn("Bearer " + legacyToken);
        when(claims.getSubject()).thenReturn(userId.toString());
        when(claims.get("ver")).thenReturn(null);
        when(tokenProvider.parseAccessToken(legacyToken)).thenReturn(claims);
        when(customUserDetailsService.loadUserById(userId)).thenReturn(principal);
        when(principal.isEnabled()).thenReturn(true);

        filter.doFilter(request, response, filterChain);

        org.junit.jupiter.api.Assertions.assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain).doFilter(request, response);
    }

    private void stubToken(long version) {
        when(request.getHeader("Authorization")).thenReturn("Bearer " + token);
        when(tokenProvider.parseAccessToken(token)).thenReturn(claims);
        when(claims.getSubject()).thenReturn(userId.toString());
        lenient().when(claims.get("ver")).thenReturn(version);
        lenient().when(claims.getId()).thenReturn("jti-1");
    }
}
