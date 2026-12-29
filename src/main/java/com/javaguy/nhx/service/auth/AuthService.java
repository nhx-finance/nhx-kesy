package com.javaguy.nhx.service.auth;

import com.javaguy.nhx.config.JwtConfig;
import com.javaguy.nhx.exception.custom.AccountDisabledException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.EmailNotVerifiedException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.TooManyRequestsException;
import com.javaguy.nhx.exception.custom.UnauthorizedException;
import com.javaguy.nhx.model.dto.request.ForgotPasswordRequest;
import com.javaguy.nhx.model.dto.request.LoginRequest;
import com.javaguy.nhx.model.dto.request.ResetPasswordRequest;
import com.javaguy.nhx.model.dto.request.SignupRequest;
import com.javaguy.nhx.model.dto.request.VerifyOtpRequest;
import com.javaguy.nhx.model.dto.response.AuthResponse;
import com.javaguy.nhx.model.entity.RefreshToken;
import com.javaguy.nhx.model.entity.RevokedAccessToken;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.OtpPurpose;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.model.enums.UserRole;
import com.javaguy.nhx.repository.RefreshTokenRepository;
import com.javaguy.nhx.repository.RevokedAccessTokenRepository;
import com.javaguy.nhx.repository.UserRepository;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.security.UserPrincipal;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

import java.time.Clock;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
@Slf4j
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final OtpService otpService;
    private final AuthenticationManager authenticationManager;
    private final JwtTokenProvider tokenProvider;
    private final RefreshTokenRepository refreshTokenRepository;
    private final RevokedAccessTokenRepository revokedAccessTokenRepository;
    private final JwtConfig jwtConfig;
    private final Clock clock;
    private final NotificationOutboxService notificationOutboxService;
    private final RateLimitService rateLimitService;
    private final TransactionTemplate transactionTemplate;

    public AuthService(UserRepository userRepository,
                       PasswordEncoder passwordEncoder,
                       OtpService otpService,
                       AuthenticationManager authenticationManager,
                       JwtTokenProvider tokenProvider,
                       RefreshTokenRepository refreshTokenRepository,
                       RevokedAccessTokenRepository revokedAccessTokenRepository,
                       JwtConfig jwtConfig,
                       Clock clock,
                       NotificationOutboxService notificationOutboxService,
                       RateLimitService rateLimitService,
                       PlatformTransactionManager transactionManager) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.otpService = otpService;
        this.authenticationManager = authenticationManager;
        this.tokenProvider = tokenProvider;
        this.refreshTokenRepository = refreshTokenRepository;
        this.revokedAccessTokenRepository = revokedAccessTokenRepository;
        this.jwtConfig = jwtConfig;
        this.clock = clock;
        this.notificationOutboxService = notificationOutboxService;
        this.rateLimitService = rateLimitService;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Transactional
    public void signup(SignupRequest request) {
        String email = normalizeEmail(request.email());
        if (userRepository.findByEmail(email).isPresent()) {
            throw new ConflictException("Email is already registered");
        }

        User user = User.builder()
                .email(email)
                .passwordHash(passwordEncoder.encode(request.password()))
                .enabled(false)
                .emailVerified(false)
                .role(UserRole.INSTITUTIONAL_USER)
                .tokenVersion(0L)
                .build();
        userRepository.save(user);

        otpService.sendOtp(email, OtpPurpose.EMAIL_VERIFICATION);
        log.info("User registered pending verification userId={}", user.getId());
    }

    @Transactional
    public AuthResponse verifyOtp(VerifyOtpRequest request) {
        String email = normalizeEmail(request.email());
        otpService.consumeOtp(email, OtpPurpose.EMAIL_VERIFICATION, request.otp());

        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        if (user.isEmailVerified()) {
            throw new ConflictException("Email is already verified");
        }

        user.setEmailVerified(true);
        user.setEnabled(true);
        user.setVerifiedAt(Instant.now(clock));
        userRepository.save(user);

        String firstName = user.getFirstName() != null ? user.getFirstName() : "";
        notificationOutboxService.enqueueForUser(user, OutboxEventType.WELCOME_EMAIL,
                Map.of("firstName", firstName), "welcome:" + user.getId());

        AuthResponse response = createTokensForUser(user, UUID.randomUUID());
        log.info("Email verified and session issued userId={}", user.getId());
        return response;
    }

    public AuthResponse login(LoginRequest request) {
        return login(request, "unknown");
    }

    public AuthResponse login(LoginRequest request, String clientIp) {
        String email = normalizeEmail(request.email());
        rateLimitService.checkLoginAllowed(email, clientIp);

        Authentication authentication;
        try {
            authentication = authenticationManager.authenticate(
                    new UsernamePasswordAuthenticationToken(email, request.password()));
        } catch (BadCredentialsException | UsernameNotFoundException ex) {
            rateLimitService.recordLoginFailure(email, clientIp);
            throw new UnauthorizedException("Invalid email or password");
        } catch (DisabledException ex) {
            throw new AccountDisabledException("Account is disabled");
        }

        UserPrincipal userPrincipal = (UserPrincipal) authentication.getPrincipal();
        User user = userRepository.findById(userPrincipal.getId())
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        if (!user.isEmailVerified()) {
            throw new EmailNotVerifiedException("Please verify your email before logging in");
        }
        if (!user.isEnabled()) {
            throw new AccountDisabledException("Account is disabled");
        }

        rateLimitService.resetLoginAttempts(email, clientIp);
        user.setLastLoginAt(Instant.now(clock));
        userRepository.save(user);

        AuthResponse response = createTokensForUser(user, UUID.randomUUID());
        log.info("User logged in userId={}", user.getId());
        return response;
    }

    public AuthResponse refreshToken(String rawToken) {
        if (!StringUtils.hasText(rawToken)) {
            throw new UnauthorizedException("Invalid refresh token");
        }

        RotationOutcome outcome = transactionTemplate.execute(status -> rotateLocked(rawToken));
        if (outcome == null) {
            throw new UnauthorizedException("Invalid refresh token");
        }
        if (outcome.disabledAccount()) {
            throw new AccountDisabledException(outcome.failureMessage());
        }
        if (outcome.failureMessage() != null) {
            throw new UnauthorizedException(outcome.failureMessage());
        }
        return outcome.response();
    }

    public void logout(String refreshTokenRaw) {
        logout(refreshTokenRaw, null);
    }

    public void logout(String refreshTokenRaw, String accessTokenRaw) {
        if (StringUtils.hasText(refreshTokenRaw)) {
            try {
                transactionTemplate.executeWithoutResult(status -> {
                    String hash = JwtTokenProvider.hashToken(refreshTokenRaw);
                    Instant now = Instant.now(clock);
                    refreshTokenRepository.findByTokenHash(hash).ifPresent(token -> {
                        token.setRevokedAt(now);
                        refreshTokenRepository.revokeFamily(token.getFamilyId(), now);
                    });
                });
            } catch (RuntimeException ex) {
                log.warn("Refresh token revocation failed during logout type={}", ex.getClass().getSimpleName());
            }
        }

        if (StringUtils.hasText(accessTokenRaw)) {
            try {
                Claims claims = tokenProvider.parseAccessToken(accessTokenRaw);
                String jti = claims.getId();
                Instant expiresAt = claims.getExpiration() != null
                        ? claims.getExpiration().toInstant() : Instant.now(clock);
                if (StringUtils.hasText(jti)) {
                    Instant now = Instant.now(clock);
                    transactionTemplate.executeWithoutResult(status -> {
                        if (!revokedAccessTokenRepository.existsByJti(jti)) {
                            revokedAccessTokenRepository.save(RevokedAccessToken.builder()
                                    .jti(jti)
                                    .expiresAt(expiresAt)
                                    .createdAt(now)
                                    .build());
                        }
                    });
                }
            } catch (DataIntegrityViolationException ex) {
                log.debug("Access token already denylisted during logout");
            } catch (JwtException | IllegalArgumentException ex) {
                log.debug("Access token not denylisted during logout: {}", ex.getClass().getSimpleName());
            }
        }
    }

    @Transactional
    public void logoutAllDevices(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        user.setTokenVersion(user.getTokenVersion() + 1);
        userRepository.save(user);
        refreshTokenRepository.revokeAllByUserId(userId, Instant.now(clock));
        log.info("Logged out all devices userId={}", userId);
    }

    public void forgotPassword(ForgotPasswordRequest request) {
        forgotPassword(request, "unknown");
    }

    public void forgotPassword(ForgotPasswordRequest request, String clientIp) {
        rateLimitService.checkPublicEmailFlowAllowed(clientIp);
        String email = normalizeEmail(request.email());

        try {
            userRepository.findByEmail(email).ifPresent(user -> {
                if (user.isEnabled()) {
                    otpService.sendPasswordResetOtp(email);
                }
            });
        } catch (TooManyRequestsException ex) {
            log.debug("Password reset OTP suppressed by cooldown or hourly limit");
        } catch (RuntimeException ex) {
            log.warn("Password reset OTP enqueue failed type={}", ex.getClass().getSimpleName());
        }
    }

    public void resendVerificationOtp(String email) {
        resendVerificationOtp(email, "unknown");
    }

    public void resendVerificationOtp(String email, String clientIp) {
        rateLimitService.checkPublicEmailFlowAllowed(clientIp);
        String normalizedEmail = normalizeEmail(email);

        try {
            userRepository.findByEmail(normalizedEmail).ifPresent(user -> {
                if (!user.isEmailVerified()) {
                    otpService.sendOtp(normalizedEmail, OtpPurpose.EMAIL_VERIFICATION);
                }
            });
        } catch (TooManyRequestsException ex) {
            log.debug("Verification OTP resend suppressed by cooldown or hourly limit");
        } catch (RuntimeException ex) {
            log.warn("Verification OTP resend enqueue failed type={}", ex.getClass().getSimpleName());
        }
    }

    @Transactional
    public void resetPassword(ResetPasswordRequest request) {
        String email = normalizeEmail(request.email());
        otpService.consumeOtp(email, OtpPurpose.PASSWORD_RESET, request.otp());

        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        user.setPasswordHash(passwordEncoder.encode(request.newPassword()));
        user.setTokenVersion(user.getTokenVersion() + 1);
        userRepository.save(user);

        Instant now = Instant.now(clock);
        refreshTokenRepository.revokeAllByUserId(user.getId(), now);
        otpService.invalidateAllUnusedOtps(email);
        log.info("Password reset completed userId={}", user.getId());
    }

    @Transactional
    public void setUserEnabled(UUID userId, boolean enabled) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        user.setEnabled(enabled);
        user.setTokenVersion(user.getTokenVersion() + 1);
        userRepository.save(user);
        if (!enabled) {
            refreshTokenRepository.revokeAllByUserId(userId, Instant.now(clock));
        }
        log.info("Admin updated account enabled state userId={} enabled={}", userId, enabled);
    }

    private RotationOutcome rotateLocked(String rawToken) {
        String hash = JwtTokenProvider.hashToken(rawToken);
        Instant now = Instant.now(clock);
        RefreshToken existing = refreshTokenRepository.findByTokenHash(hash).orElse(null);

        if (existing == null) {
            return RotationOutcome.failure(false, "Invalid refresh token");
        }

        if (existing.isRevokedOrUsed()) {
            refreshTokenRepository.revokeFamily(existing.getFamilyId(), now);
            log.warn("Refresh token replay detected familyId={}", existing.getFamilyId());
            return RotationOutcome.failure(false, "Refresh token reuse detected; session revoked");
        }

        if (existing.getExpiryDate().isBefore(now)) {
            existing.setRevokedAt(now);
            refreshTokenRepository.save(existing);
            return RotationOutcome.failure(false, "Refresh token expired. Please login again");
        }

        User user = existing.getUser();
        if (user == null || !user.isEnabled()) {
            refreshTokenRepository.revokeAllByUserId(user != null ? user.getId() : null, now);
            return RotationOutcome.disabled("Account is disabled");
        }

        String newRefreshRaw = tokenProvider.generateRefreshToken();
        String newRefreshHash = JwtTokenProvider.hashToken(newRefreshRaw);

        existing.setUsedAt(now);
        existing.setRevokedAt(now);
        existing.setReplacedByHash(newRefreshHash);
        refreshTokenRepository.save(existing);

        RefreshToken replacement = RefreshToken.builder()
                .user(user)
                .tokenHash(newRefreshHash)
                .familyId(existing.getFamilyId())
                .expiryDate(now.plus(jwtConfig.getRefreshTokenExpiry()))
                .createdAt(now)
                .usedAt(null)
                .revokedAt(null)
                .build();
        refreshTokenRepository.save(replacement);

        String newAccessToken = tokenProvider.generateToken(user.getId(), user.getTokenVersion());
        AuthResponse response = AuthResponse.builder()
                .userId(user.getId())
                .accessToken(newAccessToken)
                .refreshToken(newRefreshRaw)
                .expiresIn(jwtConfig.getAccessTokenExpiry().toSeconds())
                .role(user.getRole().name())
                .build();
        return RotationOutcome.success(response);
    }

    private AuthResponse createTokensForUser(User user, UUID familyId) {
        String accessToken = tokenProvider.generateToken(user.getId(), user.getTokenVersion());
        String rawRefreshToken = tokenProvider.generateRefreshToken();
        Instant now = Instant.now(clock);

        RefreshToken refreshToken = RefreshToken.builder()
                .user(user)
                .tokenHash(JwtTokenProvider.hashToken(rawRefreshToken))
                .familyId(familyId)
                .expiryDate(now.plus(jwtConfig.getRefreshTokenExpiry()))
                .createdAt(now)
                .usedAt(null)
                .revokedAt(null)
                .build();
        refreshTokenRepository.save(refreshToken);

        return AuthResponse.builder()
                .userId(user.getId())
                .accessToken(accessToken)
                .refreshToken(rawRefreshToken)
                .expiresIn(jwtConfig.getAccessTokenExpiry().toSeconds())
                .role(user.getRole().name())
                .build();
    }

    private String normalizeEmail(String email) {
        if (email == null) {
            return "";
        }
        return email.toLowerCase(Locale.ROOT).trim();
    }

    private record RotationOutcome(AuthResponse response, String failureMessage, boolean disabledAccount) {
        static RotationOutcome success(AuthResponse response) {
            return new RotationOutcome(response, null, false);
        }

        static RotationOutcome failure(boolean disabledAccount, String message) {
            return new RotationOutcome(null, message, disabledAccount);
        }

        static RotationOutcome disabled(String message) {
            return new RotationOutcome(null, message, true);
        }
    }
}
