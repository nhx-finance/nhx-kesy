package com.javaguy.nhx.controller;

import com.javaguy.nhx.exception.custom.UnauthorizedException;
import com.javaguy.nhx.model.dto.request.ForgotPasswordRequest;
import com.javaguy.nhx.model.dto.request.LoginRequest;
import com.javaguy.nhx.model.dto.request.ResendOtpRequest;
import com.javaguy.nhx.model.dto.request.ResetPasswordRequest;
import com.javaguy.nhx.model.dto.request.SignupRequest;
import com.javaguy.nhx.model.dto.request.VerifyOtpRequest;
import com.javaguy.nhx.model.dto.response.AuthResponse;
import com.javaguy.nhx.model.dto.response.AuthSessionResponse;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.service.auth.AuthService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
@Tag(name = "Authentication", description = "User authentication and authorization APIs")
public class AuthController {

    private final AuthService authService;
    private final JwtTokenProvider jwtTokenProvider;

    @Operation(summary = "Register a new user", description = "Registers a new user with email and password, and queues an OTP for verification.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "201", description = "OTP queued for delivery",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = Map.class))),
            @ApiResponse(responseCode = "400", description = "Invalid input",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "409", description = "Email already registered",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/signup")
    public ResponseEntity<Map<String, String>> signup(@Valid @RequestBody SignupRequest request) {
        authService.signup(request);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(Map.of("message", "OTP sent to email"));
    }

    @Operation(summary = "Verify OTP and login", description = "Verifies the provided OTP and sets session cookies.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "OTP verified and user logged in",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = AuthSessionResponse.class))),
            @ApiResponse(responseCode = "401", description = "Invalid or expired OTP",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "404", description = "User not found",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/verify-otp")
    public ResponseEntity<AuthSessionResponse> verifyOtp(@Valid @RequestBody VerifyOtpRequest request) {
        AuthResponse authResponse = authService.verifyOtp(request);
        return buildSessionResponseWithCookies(authResponse);
    }

    @Operation(summary = "User login", description = "Authenticates a user and sets HTTP-only session cookies.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "User logged in successfully",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = AuthSessionResponse.class))),
            @ApiResponse(responseCode = "401", description = "Invalid credentials",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "429", description = "Too many login attempts",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/login")
    public ResponseEntity<AuthSessionResponse> login(@Valid @RequestBody LoginRequest request,
                                                     HttpServletRequest httpRequest) {
        AuthResponse authResponse = authService.login(request, httpRequest.getRemoteAddr());
        return buildSessionResponseWithCookies(authResponse);
    }

    @Operation(summary = "Refresh access token", description = "Rotates the refresh cookie and sets rotated session cookies.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Token refreshed successfully",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = AuthSessionResponse.class))),
            @ApiResponse(responseCode = "401", description = "Invalid, expired, or missing refresh token",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/refresh")
    public ResponseEntity<AuthSessionResponse> refresh(HttpServletRequest request) {
        String refreshToken = extractCookieValue(request, jwtTokenProvider.getJwtRefreshCookieName());
        if (!StringUtils.hasText(refreshToken)) {
            throw new UnauthorizedException("Missing refresh token");
        }

        AuthResponse authResponse = authService.refreshToken(refreshToken);
        return buildSessionResponseWithCookies(authResponse);
    }

    @Operation(summary = "Logout user", description = "Revokes the refresh session, denylist access token, and clears cookies.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "User logged out successfully",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = Map.class))),
            @ApiResponse(responseCode = "403", description = "CSRF token missing or invalid",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/logout")
    public ResponseEntity<Map<String, String>> logout(HttpServletRequest request) {
        String refreshToken = extractCookieValue(request, jwtTokenProvider.getJwtRefreshCookieName());
        String accessToken = extractAccessToken(request);

        if (StringUtils.hasText(refreshToken) || StringUtils.hasText(accessToken)) {
            authService.logout(refreshToken, accessToken);
        }

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, jwtTokenProvider.getCleanJwtCookie().toString())
                .header(HttpHeaders.SET_COOKIE, jwtTokenProvider.getCleanJwtRefreshCookie().toString())
                .body(Map.of("message", "Logged out successfully"));
    }

    @Operation(summary = "Resend verification OTP", description = "Queues a verification OTP when the account is unverified.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Generic acknowledgement",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = Map.class))),
            @ApiResponse(responseCode = "400", description = "Invalid email format",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/resend-otp")
    public ResponseEntity<Map<String, String>> resendOtp(@Valid @RequestBody ResendOtpRequest request,
                                                         HttpServletRequest httpRequest) {
        authService.resendVerificationOtp(request.email(), httpRequest.getRemoteAddr());
        return ResponseEntity.ok(Map.of("message", "If the email exists, a verification code has been sent"));
    }

    @Operation(summary = "Request password reset", description = "Sends a password reset OTP if the account exists.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "If the email exists, an OTP will be sent",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = Map.class))),
            @ApiResponse(responseCode = "400", description = "Invalid email format",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "429", description = "Too many requests from this IP",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/forgot-password")
    public ResponseEntity<Map<String, String>> forgotPassword(@Valid @RequestBody ForgotPasswordRequest request,
                                                             HttpServletRequest httpRequest) {
        authService.forgotPassword(request, httpRequest.getRemoteAddr());
        return ResponseEntity.ok(Map.of("message", "If the email exists, a password reset code has been sent"));
    }

    @Operation(summary = "Reset password", description = "Resets password with a password-reset OTP and invalidates existing sessions.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "Password reset successfully",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = Map.class))),
            @ApiResponse(responseCode = "401", description = "Invalid or expired OTP",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class))),
            @ApiResponse(responseCode = "400", description = "Invalid password or OTP format",
                    content = @Content(mediaType = "application/problem+json",
                            schema = @Schema(implementation = ProblemDetail.class)))
    })
    @PostMapping("/reset-password")
    public ResponseEntity<Map<String, String>> resetPassword(@Valid @RequestBody ResetPasswordRequest request) {
        authService.resetPassword(request);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, jwtTokenProvider.getCleanJwtCookie().toString())
                .header(HttpHeaders.SET_COOKIE, jwtTokenProvider.getCleanJwtRefreshCookie().toString())
                .body(Map.of("message", "Password reset successfully"));
    }

    @Operation(summary = "Get CSRF token", description = "Issues a CSRF cookie and returns the token for the X-XSRF-TOKEN header.")
    @ApiResponses(value = {
            @ApiResponse(responseCode = "200", description = "CSRF token",
                    content = @Content(mediaType = "application/json",
                            schema = @Schema(implementation = Map.class)))
    })
    @GetMapping("/csrf")
    public ResponseEntity<Map<String, String>> csrf(CsrfToken csrfToken) {
        return ResponseEntity.ok(Map.of("token", csrfToken.getToken()));
    }

    private ResponseEntity<AuthSessionResponse> buildSessionResponseWithCookies(AuthResponse authResponse) {
        ResponseCookie accessCookie = jwtTokenProvider.generateJwtCookie(authResponse.getAccessToken());
        ResponseCookie refreshCookie = jwtTokenProvider.generateJwtRefreshCookie(authResponse.getRefreshToken());

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, accessCookie.toString())
                .header(HttpHeaders.SET_COOKIE, refreshCookie.toString())
                .body(AuthSessionResponse.from(authResponse));
    }

    private String extractAccessToken(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (StringUtils.hasText(authorization) && authorization.startsWith("Bearer ")) {
            String token = authorization.substring(7).trim();
            if (StringUtils.hasText(token)) {
                return token;
            }
        }
        String cookieName = jwtTokenProvider.getAccessCookieName();
        if (!StringUtils.hasText(cookieName)) {
            cookieName = "accessToken";
        }
        return extractCookieValue(request, cookieName);
    }

    private String extractCookieValue(HttpServletRequest request, String cookieName) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null || cookieName == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (cookie != null && cookieName.equals(cookie.getName())) {
                return cookie.getValue();
            }
        }
        return null;
    }
}
