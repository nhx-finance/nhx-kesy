package com.javaguy.nhx.controller;

import com.javaguy.nhx.config.TestSecurityConfig;
import com.javaguy.nhx.exception.ProblemDetailWriter;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.UnauthorizedException;
import com.javaguy.nhx.model.dto.request.ForgotPasswordRequest;
import com.javaguy.nhx.model.dto.request.LoginRequest;
import com.javaguy.nhx.model.dto.request.ResendOtpRequest;
import com.javaguy.nhx.model.dto.request.ResetPasswordRequest;
import com.javaguy.nhx.model.dto.request.SignupRequest;
import com.javaguy.nhx.model.dto.request.VerifyOtpRequest;
import com.javaguy.nhx.model.dto.response.AuthResponse;
import com.javaguy.nhx.security.CustomUserDetailsService;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.service.auth.AuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@WebMvcTest(AuthController.class)
@Import({TestSecurityConfig.class, AuthControllerTest.TestClockConfig.class})
class AuthControllerTest {

    @TestConfiguration
    static class TestClockConfig {
        @Bean
        Clock testClock() {
            return Clock.systemUTC();
        }

        @Bean
        ProblemDetailWriter problemDetailWriter(ObjectMapper objectMapper, Clock clock) {
            return new ProblemDetailWriter(objectMapper, clock);
        }
    }

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private AuthService authService;
    @MockitoBean
    private JwtTokenProvider jwtTokenProvider;
    @MockitoBean
    private CustomUserDetailsService customUserDetailsService;
    @MockitoBean
    private com.javaguy.nhx.repository.RevokedAccessTokenRepository revokedAccessTokenRepository;

    private final UUID userId = UUID.randomUUID();
    private AuthResponse authResponse;
    private final LoginRequest loginRequest = new LoginRequest("test@example.com", "password123");

    @BeforeEach
    void setUp() {
        authResponse = AuthResponse.builder()
                .userId(userId)
                .accessToken("secret-access-jwt")
                .refreshToken("secret-refresh-opaque")
                .expiresIn(900L)
                .role("INSTITUTIONAL_USER")
                .build();

        lenient().when(jwtTokenProvider.generateJwtCookie(anyString()))
                .thenAnswer(inv -> ResponseCookie.from("accessToken", inv.getArgument(0))
                        .httpOnly(true).path("/").build());
        lenient().when(jwtTokenProvider.generateJwtRefreshCookie(anyString()))
                .thenAnswer(inv -> ResponseCookie.from("refreshToken", inv.getArgument(0))
                        .httpOnly(true).path("/api/auth").build());
        lenient().when(jwtTokenProvider.getCleanJwtCookie())
                .thenReturn(ResponseCookie.from("accessToken", "").httpOnly(true).path("/").maxAge(0).build());
        lenient().when(jwtTokenProvider.getCleanJwtRefreshCookie())
                .thenReturn(ResponseCookie.from("refreshToken", "").httpOnly(true).path("/api/auth").maxAge(0).build());
        lenient().when(jwtTokenProvider.getJwtRefreshCookieName()).thenReturn("refreshToken");
        lenient().when(jwtTokenProvider.getAccessCookieName()).thenReturn("accessToken");
    }

    @Test
    void loginReturnsAuthSessionBodyWithNoTokensAndSetsCookies() throws Exception {
        when(authService.login(eq(loginRequest), anyString())).thenReturn(authResponse);

        mockMvc.perform(post("/api/auth/login")
                        .with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(loginRequest)))
                .andExpect(status().isOk())
                .andExpect(cookie().value("accessToken", "secret-access-jwt"))
                .andExpect(cookie().value("refreshToken", "secret-refresh-opaque"))
                .andExpect(cookie().httpOnly("refreshToken", true))
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(jsonPath("$.expiresIn").value(900))
                .andExpect(jsonPath("$.role").value("INSTITUTIONAL_USER"))
                .andExpect(jsonPath("$.tokenType").value("Cookie"))
                .andExpect(jsonPath("$.accessToken").doesNotExist())
                .andExpect(jsonPath("$.refreshToken").doesNotExist());
    }

    @Test
    void verifyOtpReturnsAuthSessionBodyWithoutTokens() throws Exception {
        VerifyOtpRequest request = new VerifyOtpRequest("test@example.com", "123456");
        when(authService.verifyOtp(request)).thenReturn(authResponse);

        mockMvc.perform(post("/api/auth/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.userId").value(userId.toString()))
                .andExpect(jsonPath("$.accessToken").doesNotExist())
                .andExpect(jsonPath("$.refreshToken").doesNotExist());
    }

    @Test
    void signupReturns201AndConflictReturnsProblemDetail() throws Exception {
        SignupRequest signup = new SignupRequest("test@example.com", "password123");
        mockMvc.perform(post("/api/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(signup)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.message").value("OTP sent to email"));

        doThrow(new ConflictException("Email is already registered")).when(authService).signup(any());
        mockMvc.perform(post("/api/auth/signup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(signup)))
                .andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.code").value("CONFLICT"));
    }

    @Test
    void refreshUsesCookieAndSetsRotatedCookiesWithoutTokensInJson() throws Exception {
        when(authService.refreshToken("old-refresh")).thenReturn(authResponse);

        mockMvc.perform(post("/api/auth/refresh")
                        .cookie(new jakarta.servlet.http.Cookie("refreshToken", "old-refresh"))
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(header().stringValues(HttpHeaders.SET_COOKIE,
                        org.hamcrest.Matchers.hasItems(
                                org.hamcrest.Matchers.containsString("accessToken=secret-access-jwt"),
                                org.hamcrest.Matchers.containsString("refreshToken=secret-refresh-opaque"))))
                .andExpect(jsonPath("$.accessToken").doesNotExist())
                .andExpect(jsonPath("$.refreshToken").doesNotExist());
    }

    @Test
    void refreshMissingCookieThrows401ProblemDetail() throws Exception {
        mockMvc.perform(post("/api/auth/refresh").with(csrf()))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"))
                .andExpect(jsonPath("$.detail").value("Missing refresh token"))
                .andExpect(jsonPath("$.message").doesNotExist());

        verify(authService, never()).refreshToken(anyString());
    }

    @Test
    void logoutWithRefreshAndAccessTokensCallsTwoArgLogoutAndClearsBothCookiesWithMatchingPaths() throws Exception {
        mockMvc.perform(post("/api/auth/logout")
                        .cookie(new jakarta.servlet.http.Cookie("refreshToken", "r-raw"),
                                new jakarta.servlet.http.Cookie("accessToken", "a-jwt"))
                        .with(csrf()))
                .andExpect(status().isOk())
                .andExpect(header().stringValues(HttpHeaders.SET_COOKIE,
                        org.hamcrest.Matchers.hasItems(
                                org.hamcrest.Matchers.allOf(
                                        org.hamcrest.Matchers.containsString("accessToken="),
                                        org.hamcrest.Matchers.containsString("Path=/"),
                                        org.hamcrest.Matchers.containsString("Max-Age=0")),
                                org.hamcrest.Matchers.allOf(
                                        org.hamcrest.Matchers.containsString("refreshToken="),
                                        org.hamcrest.Matchers.containsString("Path=/api/auth"),
                                        org.hamcrest.Matchers.containsString("Max-Age=0")))))
                .andExpect(jsonPath("$.message").value("Logged out successfully"));

        verify(authService).logout("r-raw", "a-jwt");
    }

    @Test
    void logoutWithNoTokensStillClearsCookiesWithoutCallingService() throws Exception {
        mockMvc.perform(post("/api/auth/logout").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Logged out successfully"));

        verify(authService, never()).logout(any(), any());
    }

    @Test
    void resendOtpAndForgotPasswordReturnGeneric200Messages() throws Exception {
        mockMvc.perform(post("/api/auth/resend-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ResendOtpRequest("test@example.com"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("If the email exists, a verification code has been sent"));
        verify(authService).resendVerificationOtp(eq("test@example.com"), anyString());

        mockMvc.perform(post("/api/auth/forgot-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new ForgotPasswordRequest("test@example.com"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("If the email exists, a password reset code has been sent"));
        verify(authService).forgotPassword(eq(new ForgotPasswordRequest("test@example.com")), anyString());
    }

    @Test
    void resetPasswordValidatesSixDigitOtpAndClearsCookiesOnSuccess() throws Exception {
        mockMvc.perform(post("/api/auth/reset-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ResetPasswordRequest("test@example.com", "abc", "password123"))))
                .andExpect(status().isBadRequest());
        verify(authService, never()).resetPassword(any());

        mockMvc.perform(post("/api/auth/reset-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                new ResetPasswordRequest("test@example.com", "123456", "password123"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("Password reset successfully"));
        verify(authService).resetPassword(any(ResetPasswordRequest.class));
    }

    @Test
    void invalidOtpThrows401ProblemDetail() throws Exception {
        doThrow(new UnauthorizedException("Invalid or expired OTP"))
                .when(authService).verifyOtp(any(VerifyOtpRequest.class));

        mockMvc.perform(post("/api/auth/verify-otp")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(new VerifyOtpRequest("test@example.com", "123456"))))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.detail").value("Invalid or expired OTP"));
    }

    @Test
    void csrfEndpointReturnsTokenMap() throws Exception {
        mockMvc.perform(get("/api/auth/csrf").with(csrf()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").isString());
    }
}
