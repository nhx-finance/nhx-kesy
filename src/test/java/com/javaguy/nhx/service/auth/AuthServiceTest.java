package com.javaguy.nhx.service.auth;

import com.javaguy.nhx.config.JwtConfig;
import com.javaguy.nhx.config.properties.OtpProperties;
import com.javaguy.nhx.exception.custom.AccountDisabledException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.EmailNotVerifiedException;
import com.javaguy.nhx.exception.custom.TooManyRequestsException;
import com.javaguy.nhx.exception.custom.UnauthorizedException;
import com.javaguy.nhx.model.dto.request.ForgotPasswordRequest;
import com.javaguy.nhx.model.dto.request.LoginRequest;
import com.javaguy.nhx.model.dto.request.ResetPasswordRequest;
import com.javaguy.nhx.model.dto.request.SignupRequest;
import com.javaguy.nhx.model.dto.request.VerifyOtpRequest;
import com.javaguy.nhx.model.dto.response.AuthResponse;
import com.javaguy.nhx.model.entity.RefreshToken;
import com.javaguy.nhx.model.entity.Otp;
import com.javaguy.nhx.model.entity.RevokedAccessToken;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.OtpPurpose;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.model.enums.UserRole;
import com.javaguy.nhx.repository.OtpRepository;
import com.javaguy.nhx.repository.RefreshTokenRepository;
import com.javaguy.nhx.repository.RevokedAccessTokenRepository;
import com.javaguy.nhx.repository.UserRepository;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.security.UserPrincipal;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import com.javaguy.nhx.util.OtpGenerator;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");
    private static final String EMAIL = "test@example.com";

    @Mock private UserRepository userRepository;
    @Mock private PasswordEncoder passwordEncoder;
    @Mock private OtpService otpService;
    @Mock private AuthenticationManager authenticationManager;
    @Mock private JwtTokenProvider tokenProvider;
    @Mock private RefreshTokenRepository refreshTokenRepository;
    @Mock private RevokedAccessTokenRepository revokedAccessTokenRepository;
    @Mock private NotificationOutboxService notificationOutboxService;
    @Mock private RateLimitService rateLimitService;
    @Mock private PlatformTransactionManager transactionManager;
    @Mock private Authentication authentication;

    private AuthService authService;
    private JwtConfig jwtConfig;
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private UUID userId;
    private User user;

    @BeforeEach
    void setUp() {
        jwtConfig = new JwtConfig();
        jwtConfig.setSecret("mySecretKeyThatIsLongEnoughForHS256SignatureAlgorithm1234567890");
        jwtConfig.setAccessTokenExpiry(Duration.ofMinutes(15));
        jwtConfig.setRefreshTokenExpiry(Duration.ofDays(7));

        lenient().when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(inv -> new SimpleTransactionStatus());

        authService = new AuthService(userRepository, passwordEncoder, otpService, authenticationManager,
                tokenProvider, refreshTokenRepository, revokedAccessTokenRepository, jwtConfig, clock,
                notificationOutboxService, rateLimitService, transactionManager);

        userId = UUID.randomUUID();
        user = User.builder()
                .id(userId)
                .email(EMAIL)
                .passwordHash("encoded-pw")
                .emailVerified(false)
                .enabled(false)
                .role(UserRole.INSTITUTIONAL_USER)
                .tokenVersion(0L)
                .createdAt(NOW)
                .build();
    }

    @Test
    void signupNormalizesEmailDisablesUserAndSendsEmailVerificationOtpWithoutManualCreatedAt() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.empty());
        when(passwordEncoder.encode("password123")).thenReturn("bcrypt-hash");
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        authService.signup(new SignupRequest("  Test@Example.com  ", "password123"));

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(captor.capture());
        User saved = captor.getValue();
        assertThat(saved.getEmail()).isEqualTo(EMAIL);
        assertThat(saved.getPasswordHash()).isEqualTo("bcrypt-hash");
        assertThat(saved.isEnabled()).isFalse();
        assertThat(saved.isEmailVerified()).isFalse();
        assertThat(saved.getCreatedAt()).isNull();
        verify(otpService).sendOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION);
    }

    @Test
    void signupExistingEmailThrowsConflictWithoutEmailLeakEvenWhenUnverified() {
        user.setEmailVerified(false);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.signup(new SignupRequest(EMAIL.toUpperCase(), "password123")))
                .isInstanceOf(ConflictException.class)
                .hasMessageNotContaining(EMAIL);

        verify(userRepository, never()).save(any());
        verifyNoInteractions(otpService);
    }

    @Test
    void verifyOtpConsumesEmailVerificationPurposeEnablesUserEnqueuesWelcomeAndIssuesTokens() {
        user.setFirstName("Ada");
        user.setTokenVersion(5L);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
        when(tokenProvider.generateToken(userId, 5L)).thenReturn("access-jwt");
        when(tokenProvider.generateRefreshToken()).thenReturn("opaque-refresh");

        AuthResponse response = authService.verifyOtp(new VerifyOtpRequest(" Test@Example.com ", "123456"));

        verify(otpService).consumeOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION, "123456");
        assertThat(user.isEmailVerified()).isTrue();
        assertThat(user.isEnabled()).isTrue();
        assertThat(user.getVerifiedAt()).isEqualTo(NOW);
        verify(notificationOutboxService).enqueueForUser(eq(user), eq(OutboxEventType.WELCOME_EMAIL),
                eq(Map.of("firstName", "Ada")), eq("welcome:" + userId));

        ArgumentCaptor<RefreshToken> captor = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository).save(captor.capture());
        RefreshToken stored = captor.getValue();
        assertThat(stored.getTokenHash()).isEqualTo(JwtTokenProvider.hashToken("opaque-refresh"));
        assertThat(stored.getTokenHash()).isNotEqualTo("opaque-refresh");
        assertThat(stored.getFamilyId()).isNotNull();
        assertThat(stored.getExpiryDate()).isEqualTo(NOW.plus(Duration.ofDays(7)));
        assertThat(response.getAccessToken()).isEqualTo("access-jwt");
        assertThat(response.getExpiresIn()).isEqualTo(900L);
        assertThat(response.getExpiresIn()).isEqualTo(jwtConfig.getAccessTokenExpiry().toSeconds());
    }

    @Test
    void verifyOtpAlreadyVerifiedThrowsConflictAndNeverIssuesTokensOrReenables() {
        user.setEmailVerified(true);
        user.setEnabled(false);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.verifyOtp(new VerifyOtpRequest(EMAIL, "123456")))
                .isInstanceOf(ConflictException.class);

        verify(otpService).consumeOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION, "123456");
        assertThat(user.isEnabled()).isFalse();
        verify(userRepository, never()).save(any());
        verify(tokenProvider, never()).generateToken(any(UUID.class), anyLong());
        verifyNoInteractions(notificationOutboxService);
    }

    @Test
    void loginChecksThrottleBeforeAuthenticateSetsLastLoginAndReturnsSession() {
        user.setEmailVerified(true);
        user.setEnabled(true);
        user.setTokenVersion(3L);
        UserPrincipal principal = UserPrincipal.create(user);
        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class)))
                .thenReturn(authentication);
        when(authentication.getPrincipal()).thenReturn(principal);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(tokenProvider.generateToken(userId, 3L)).thenReturn("access");
        when(tokenProvider.generateRefreshToken()).thenReturn("refresh-raw");
        when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(inv -> inv.getArgument(0));

        AuthResponse response = authService.login(new LoginRequest(EMAIL, "password"), "10.0.0.1");

        InOrder order = inOrder(rateLimitService, authenticationManager);
        order.verify(rateLimitService).checkLoginAllowed(EMAIL, "10.0.0.1");
        order.verify(authenticationManager).authenticate(any(UsernamePasswordAuthenticationToken.class));
        verify(rateLimitService).resetLoginAttempts(EMAIL, "10.0.0.1");
        assertThat(user.getLastLoginAt()).isEqualTo(NOW);
        assertThat(response.getExpiresIn()).isEqualTo(900L);
        verify(refreshTokenRepository).save(any(RefreshToken.class));
    }

    @Test
    void loginBadCredentialsAndDisabledExceptionsMapToContractErrorsAndRecordFailure() {
        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class)))
                .thenThrow(new BadCredentialsException("bad"), new DisabledException("disabled"));

        assertThatThrownBy(() -> authService.login(new LoginRequest(EMAIL, "wrong"), "1.1.1.1"))
                .isInstanceOf(UnauthorizedException.class)
                .hasMessageNotContaining(EMAIL);
        assertThatThrownBy(() -> authService.login(new LoginRequest(EMAIL, "wrong"), "1.1.1.1"))
                .isInstanceOf(AccountDisabledException.class);

        verify(rateLimitService, times(1)).recordLoginFailure(EMAIL, "1.1.1.1");
    }

    @Test
    void loginThrottleRejectsBeforeCallingAuthenticationManager() {
        doThrow(new TooManyRequestsException("Too many")).when(rateLimitService)
                .checkLoginAllowed(eq(EMAIL), eq("1.1.1.1"));

        assertThatThrownBy(() -> authService.login(new LoginRequest(EMAIL, "password"), "1.1.1.1"))
                .isInstanceOf(TooManyRequestsException.class);
        verifyNoInteractions(authenticationManager);
    }

    @Test
    void refreshRotationHashesAtRestMarksOldUsedNotDeletedReusesFamilyAndUsesDurationTtl() {
        user.setEnabled(true);
        user.setTokenVersion(2L);
        UUID familyId = UUID.randomUUID();
        String oldRaw = "old-raw-refresh";
        RefreshToken old = RefreshToken.builder()
                .id(UUID.randomUUID())
                .user(user)
                .tokenHash(JwtTokenProvider.hashToken(oldRaw))
                .familyId(familyId)
                .expiryDate(NOW.plus(Duration.ofDays(1)))
                .createdAt(NOW.minus(Duration.ofHours(1)))
                .build();

        when(refreshTokenRepository.findByTokenHash(JwtTokenProvider.hashToken(oldRaw)))
                .thenReturn(Optional.of(old));
        when(tokenProvider.generateRefreshToken()).thenReturn("new-raw-refresh");
        when(tokenProvider.generateToken(userId, 2L)).thenReturn("new-access-jwt");
        when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(inv -> inv.getArgument(0));

        AuthResponse response = authService.refreshToken(oldRaw);

        ArgumentCaptor<RefreshToken> captor = ArgumentCaptor.forClass(RefreshToken.class);
        verify(refreshTokenRepository, times(2)).save(captor.capture());
        List<RefreshToken> savedRows = captor.getAllValues();
        RefreshToken replacement = savedRows.stream()
                .filter(r -> !r.isRevokedOrUsed()).findFirst().orElseThrow();

        assertThat(old.getUsedAt()).isEqualTo(NOW);
        assertThat(old.getRevokedAt()).isEqualTo(NOW);
        assertThat(old.getReplacedByHash()).isEqualTo(JwtTokenProvider.hashToken("new-raw-refresh"));

        assertThat(replacement.getTokenHash()).isEqualTo(JwtTokenProvider.hashToken("new-raw-refresh"));
        assertThat(replacement.getTokenHash()).isNotEqualTo("new-raw-refresh");
        assertThat(replacement.getFamilyId()).isEqualTo(familyId);
        assertThat(replacement.getExpiryDate()).isEqualTo(NOW.plus(Duration.ofDays(7)));
        assertThat(Duration.between(NOW, replacement.getExpiryDate())).isEqualTo(jwtConfig.getRefreshTokenExpiry());

        assertThat(response.getExpiresIn()).isEqualTo(900L);
        assertThat(response.getRefreshToken()).isEqualTo("new-raw-refresh");
        assertThat(response.getAccessToken()).isEqualTo("new-access-jwt");
        verify(refreshTokenRepository, never()).delete(any(RefreshToken.class));
        verify(transactionManager).commit(any());
        verify(transactionManager, never()).rollback(any());
    }

    @Test
    void refreshReplayOfUsedTokenRevokesWholeFamilyInCommittedTransactionAndThrows401() {
        user.setEnabled(true);
        UUID familyId = UUID.randomUUID();
        RefreshToken usedToken = RefreshToken.builder()
                .user(user)
                .tokenHash("hash")
                .familyId(familyId)
                .expiryDate(NOW.plus(Duration.ofDays(5)))
                .createdAt(NOW.minusSeconds(100))
                .usedAt(NOW.minusSeconds(10))
                .revokedAt(NOW.minusSeconds(10))
                .build();
        when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(usedToken));

        AtomicBoolean committedBeforeThrow = new AtomicBoolean(false);
        doAnswer(inv -> {
            committedBeforeThrow.set(true);
            return null;
        }).when(transactionManager).commit(any());

        assertThatThrownBy(() -> authService.refreshToken("replayed-raw"))
                .isInstanceOf(UnauthorizedException.class)
                .satisfies(ex -> assertThat(committedBeforeThrow.get()).isTrue());

        verify(refreshTokenRepository).revokeFamily(eq(familyId), eq(NOW));
        verify(tokenProvider, never()).generateToken(any(UUID.class), anyLong());
        verify(transactionManager, never()).rollback(any());
    }

    @Test
    void refreshExpiredTokenCommitsRevocationBeforeThrowing401() {
        user.setEnabled(true);
        RefreshToken expired = RefreshToken.builder()
                .user(user)
                .tokenHash("hash")
                .familyId(UUID.randomUUID())
                .expiryDate(NOW.minusSeconds(1))
                .createdAt(NOW.minusSeconds(10000))
                .build();
        when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(expired));

        assertThatThrownBy(() -> authService.refreshToken("expired-raw"))
                .isInstanceOf(UnauthorizedException.class);

        assertThat(expired.getRevokedAt()).isEqualTo(NOW);
        verify(refreshTokenRepository).save(expired);
        verify(transactionManager).commit(any());
        verify(transactionManager, never()).rollback(any());
        verify(tokenProvider, never()).generateToken(any(UUID.class), anyLong());
    }

    @Test
    void refreshDisabledAccountRevokesTokensCommitsAndThrows403() {
        user.setEnabled(false);
        RefreshToken token = RefreshToken.builder()
                .user(user)
                .tokenHash("hash")
                .familyId(UUID.randomUUID())
                .expiryDate(NOW.plus(Duration.ofDays(1)))
                .createdAt(NOW.minusSeconds(10))
                .build();
        when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(token));

        assertThatThrownBy(() -> authService.refreshToken("raw"))
                .isInstanceOf(AccountDisabledException.class);

        verify(refreshTokenRepository).revokeAllByUserId(userId, NOW);
        verify(transactionManager).commit(any());
        verifyNoInteractions(tokenProvider);
    }

    @Test
    void resetPasswordUsesPasswordResetPurposeBumpsVersionRevokesTokensAndKeepsEnabledState() {
        user.setEnabled(true);
        user.setTokenVersion(4L);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        when(passwordEncoder.encode("newPassword123")).thenReturn("new-hash");
        when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));

        authService.resetPassword(new ResetPasswordRequest(EMAIL, "654321", "newPassword123"));

        verify(otpService).consumeOtp(EMAIL, OtpPurpose.PASSWORD_RESET, "654321");
        assertThat(user.getTokenVersion()).isEqualTo(5L);
        assertThat(user.getPasswordHash()).isEqualTo("new-hash");
        assertThat(user.isEnabled()).isTrue();
        verify(refreshTokenRepository).revokeAllByUserId(userId, NOW);
        verify(otpService).invalidateAllUnusedOtps(EMAIL);
    }

    @Test
    void purposeIsolationWithRealOtpServiceBlocksCrossPurposeConsumption() {
        OtpRepository realOtpRepo = mock(OtpRepository.class);
        List<Otp> store = new ArrayList<>();
        when(realOtpRepo.save(any(Otp.class))).thenAnswer(inv -> {
            Otp o = inv.getArgument(0);
            if (o.getId() == null) {
                o.setId(UUID.randomUUID());
            }
            if (!store.contains(o)) {
                store.add(o);
            }
            return o;
        });
        when(realOtpRepo.findTopByEmailAndPurposeOrderByCreatedAtDesc(eq(EMAIL), any()))
                .thenAnswer(inv -> {
                    OtpPurpose purpose = inv.getArgument(1);
                    return store.stream().filter(o -> o.getPurpose() == purpose)
                            .max(Comparator.comparing(Otp::getCreatedAt));
                });
        when(realOtpRepo.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(eq(EMAIL), any()))
                .thenAnswer(inv -> {
                    OtpPurpose purpose = inv.getArgument(1);
                    return store.stream().filter(o -> o.getPurpose() == purpose && !o.isUsed())
                            .max(Comparator.comparing(Otp::getCreatedAt));
                });
        when(realOtpRepo.countByEmailAndPurposeAndCreatedAtAfter(eq(EMAIL), any(), any()))
                .thenAnswer(inv -> {
                    OtpPurpose purpose = inv.getArgument(1);
                    return store.stream().filter(o -> o.getPurpose() == purpose).count();
                });

        OtpProperties props = new OtpProperties(Duration.ofMinutes(10), 5, Duration.ZERO, 10,
                "test-pepper-32-bytes-minimum-value-12345");
        OtpService realOtpService = new OtpService(realOtpRepo, props, clock, notificationOutboxService, transactionManager);
        AuthService realAuthService = new AuthService(userRepository, passwordEncoder, realOtpService,
                authenticationManager, tokenProvider, refreshTokenRepository, revokedAccessTokenRepository,
                jwtConfig, clock, notificationOutboxService, rateLimitService, transactionManager);

        try (MockedStatic<OtpGenerator> gen = mockStatic(OtpGenerator.class)) {
            gen.when(OtpGenerator::generateOtp).thenReturn("111111", "222222");
            realOtpService.sendOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION);
            realOtpService.sendOtp(EMAIL, OtpPurpose.PASSWORD_RESET);

            assertThatThrownBy(() -> realAuthService.verifyOtp(new VerifyOtpRequest(EMAIL, "222222")))
                    .isInstanceOf(UnauthorizedException.class);
            assertThatThrownBy(() -> realAuthService.resetPassword(new ResetPasswordRequest(EMAIL, "111111", "newPassword123")))
                    .isInstanceOf(UnauthorizedException.class);
            verify(userRepository, never()).save(any());
            verifyNoInteractions(passwordEncoder);

            when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
            when(userRepository.save(any(User.class))).thenAnswer(inv -> inv.getArgument(0));
            when(passwordEncoder.encode("newPassword123")).thenReturn("encoded-new");
            when(tokenProvider.generateToken(eq(userId), anyLong())).thenReturn("access");
            when(tokenProvider.generateRefreshToken()).thenReturn("refresh");

            realAuthService.verifyOtp(new VerifyOtpRequest(EMAIL, "111111"));
            assertThat(user.isEmailVerified()).isTrue();
            realAuthService.resetPassword(new ResetPasswordRequest(EMAIL, "222222", "newPassword123"));
            assertThat(user.getPasswordHash()).isEqualTo("encoded-new");
        }
    }

    @Test
    void forgotPasswordReturnsGenericOutcomeForUnknownDisabledAndCooldownCasesButPropagatesIpLimit() {
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.empty(), Optional.of(user), Optional.of(user));
        user.setEnabled(true);
        assertThatCode(() -> authService.forgotPassword(new ForgotPasswordRequest(EMAIL), "ip1")).doesNotThrowAnyException();

        doThrow(new TooManyRequestsException("cooldown")).when(otpService).sendPasswordResetOtp(EMAIL);
        assertThatCode(() -> authService.forgotPassword(new ForgotPasswordRequest(EMAIL), "ip1")).doesNotThrowAnyException();

        user.setEnabled(false);
        assertThatCode(() -> authService.forgotPassword(new ForgotPasswordRequest(EMAIL), "ip1")).doesNotThrowAnyException();
        verify(otpService, times(1)).sendPasswordResetOtp(EMAIL);

        doThrow(new TooManyRequestsException("ip limit")).when(rateLimitService)
                .checkPublicEmailFlowAllowed("blocked-ip");
        assertThatThrownBy(() -> authService.forgotPassword(new ForgotPasswordRequest("unknown@example.com"), "blocked-ip"))
                .isInstanceOf(TooManyRequestsException.class);
    }

    @Test
    void resendVerificationOtpOnlySendsForUnverifiedAndSwallowsCooldown() {
        user.setEmailVerified(false);
        when(userRepository.findByEmail(EMAIL)).thenReturn(Optional.of(user));
        doThrow(new TooManyRequestsException("cooldown")).when(otpService)
                .sendOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION);
        assertThatCode(() -> authService.resendVerificationOtp(EMAIL, "ip1")).doesNotThrowAnyException();

        user.setEmailVerified(true);
        assertThatCode(() -> authService.resendVerificationOtp(EMAIL, "ip1")).doesNotThrowAnyException();
        verify(otpService, times(1)).sendOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION);
    }

    @Test
    void logoutRevokesRefreshFamilyAndDenylistsAccessTokenJti() {
        UUID familyId = UUID.randomUUID();
        RefreshToken token = RefreshToken.builder().user(user).tokenHash("h").familyId(familyId).build();
        when(refreshTokenRepository.findByTokenHash(anyString())).thenReturn(Optional.of(token));
        Claims claims = mock(Claims.class);
        when(tokenProvider.parseAccessToken("access-raw")).thenReturn(claims);
        when(claims.getId()).thenReturn("jti-xyz");
        when(claims.getExpiration()).thenReturn(java.util.Date.from(NOW.plus(Duration.ofMinutes(10))));

        assertThatCode(() -> authService.logout("refresh-raw", "access-raw")).doesNotThrowAnyException();

        verify(refreshTokenRepository).revokeFamily(eq(familyId), eq(NOW));
        ArgumentCaptor<RevokedAccessToken> captor = ArgumentCaptor.forClass(RevokedAccessToken.class);
        verify(revokedAccessTokenRepository).save(captor.capture());
        assertThat(captor.getValue().getJti()).isEqualTo("jti-xyz");
        assertThat(token.getRevokedAt()).isEqualTo(NOW);
    }

    @Test
    void logoutAllDevicesIncrementsVersionAndRevokesAllRefreshTokens() {
        user.setTokenVersion(1L);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        authService.logoutAllDevices(userId);

        assertThat(user.getTokenVersion()).isEqualTo(2L);
        verify(refreshTokenRepository).revokeAllByUserId(userId, NOW);
    }

    @Test
    void setUserEnabledDisablesBumpsVersionAndRevokesRefreshTokens() {
        user.setEnabled(true);
        user.setTokenVersion(2L);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        authService.setUserEnabled(userId, false);

        assertThat(user.isEnabled()).isFalse();
        assertThat(user.getTokenVersion()).isEqualTo(3L);
        verify(refreshTokenRepository).revokeAllByUserId(userId, NOW);
    }

    @Test
    void loginUnverifiedAndDisabledManualChecksThrowExpectedExceptions() {
        UserPrincipal principal = new UserPrincipal(userId, EMAIL, "encoded-pw", List.of(), true, 0L);
        when(authenticationManager.authenticate(any())).thenReturn(authentication);
        when(authentication.getPrincipal()).thenReturn(principal);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.login(new LoginRequest(EMAIL, "pw")))
                .isInstanceOf(EmailNotVerifiedException.class);

        user.setEmailVerified(true);
        user.setEnabled(false);
        assertThatThrownBy(() -> authService.login(new LoginRequest(EMAIL, "pw")))
                .isInstanceOf(AccountDisabledException.class);
    }
}
