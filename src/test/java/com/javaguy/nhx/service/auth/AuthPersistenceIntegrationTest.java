package com.javaguy.nhx.service.auth;

import com.javaguy.nhx.BaseIntegrationTest;
import com.javaguy.nhx.config.JwtConfig;
import com.javaguy.nhx.config.properties.OtpProperties;
import com.javaguy.nhx.exception.custom.UnauthorizedException;
import com.javaguy.nhx.model.dto.response.AuthResponse;
import com.javaguy.nhx.model.entity.Otp;
import com.javaguy.nhx.model.entity.RefreshToken;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.OtpPurpose;
import com.javaguy.nhx.model.enums.UserRole;
import com.javaguy.nhx.repository.OtpRepository;
import com.javaguy.nhx.repository.RefreshTokenRepository;
import com.javaguy.nhx.repository.UserRepository;
import com.javaguy.nhx.security.JwtTokenProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@AutoConfigureMockMvc
class AuthPersistenceIntegrationTest extends BaseIntegrationTest {

    @Autowired
    private UserRepository userRepository;
    @Autowired
    private RefreshTokenRepository refreshTokenRepository;
    @Autowired
    private OtpRepository otpRepository;
    @Autowired
    private AuthService authService;
    @Autowired
    private OtpService otpService;
    @Autowired
    private JwtTokenProvider jwtTokenProvider;
    @Autowired
    private JwtConfig jwtConfig;
    @Autowired
    private OtpProperties otpProperties;
    @Autowired
    private PasswordEncoder passwordEncoder;
    @Autowired
    private Clock clock;
    @Autowired
    private JdbcTemplate jdbcTemplate;
    @Autowired
    private MockMvc mockMvc;

    @BeforeEach
    void cleanDatabase() {
        jdbcTemplate.execute("""
                TRUNCATE TABLE notification_outbox, revoked_access_tokens, otps, refresh_tokens,
                    kyc_documents, wallets, mints, users RESTART IDENTITY CASCADE
                """);
    }

    @Test
    void concurrentUseOfOneOtpSucceedsAtMostOnce() throws Exception {
        String email = "otp-race@example.com";
        String rawCode = "482915";
        OtpPurpose purpose = OtpPurpose.EMAIL_VERIFICATION;
        Instant now = Instant.now(clock);

        Otp otp = otpRepository.saveAndFlush(Otp.builder()
                .email(email)
                .codeHash(hmacHex(email, purpose, rawCode))
                .purpose(purpose)
                .expiryTime(now.plus(otpProperties.expiry()))
                .used(false)
                .attemptCount(0)
                .maxAttempts(otpProperties.maxAttempts())
                .createdAt(now)
                .build());

        int threads = 8;
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        runConcurrently(threads, () -> {
            try {
                otpService.consumeOtp(email, purpose, rawCode);
                successes.incrementAndGet();
            } catch (UnauthorizedException ex) {
                rejected.incrementAndGet();
            }
        });

        assertThat(successes.get()).isEqualTo(1);
        assertThat(rejected.get()).isEqualTo(threads - 1);
        Otp reloaded = otpRepository.findById(otp.getId()).orElseThrow();
        assertThat(reloaded.isUsed()).isTrue();
    }

    @Test
    void replayOfRotatedRefreshTokenRevokesEntireFamilyDespite401Exception() {
        User user = createUser(true, true);
        UUID familyId = UUID.randomUUID();
        String originalRaw = jwtTokenProvider.generateRefreshToken();
        saveRefreshToken(user, originalRaw, familyId, Instant.now(clock).plus(jwtConfig.getRefreshTokenExpiry()));

        AuthResponse rotated = authService.refreshToken(originalRaw);
        assertThat(rotated.getRefreshToken()).isNotEqualTo(originalRaw);

        List<RefreshToken> afterRotation = refreshTokenRepository.findByFamilyId(familyId);
        assertThat(afterRotation).hasSize(2);
        RefreshToken oldRow = afterRotation.stream()
                .filter(r -> JwtTokenProvider.hashToken(originalRaw).equals(r.getTokenHash()))
                .findFirst().orElseThrow();
        assertThat(oldRow.getUsedAt()).isNotNull();
        assertThat(oldRow.getRevokedAt()).isNotNull();

        try {
            authService.refreshToken(originalRaw);
            fail("Expected replay of used refresh token to throw UnauthorizedException");
        } catch (UnauthorizedException expected) {
            assertThat(expected.getStatus().value()).isEqualTo(401);
        }

        List<RefreshToken> afterReplay = refreshTokenRepository.findByFamilyId(familyId);
        assertThat(afterReplay).hasSize(2).allSatisfy(token -> assertThat(token.getRevokedAt()).isNotNull());
    }

    @Test
    void twentyConcurrentRefreshesOfSameTokenProduceExactlyOneSuccessfulRotation() throws Exception {
        User user = createUser(true, true);
        UUID familyId = UUID.randomUUID();
        String rawToken = jwtTokenProvider.generateRefreshToken();
        saveRefreshToken(user, rawToken, familyId, Instant.now(clock).plus(jwtConfig.getRefreshTokenExpiry()));

        int threads = 20;
        AtomicInteger successes = new AtomicInteger();
        AtomicInteger unauthorized = new AtomicInteger();
        List<Throwable> unexpected = new ArrayList<>();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();

        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        AuthResponse response = authService.refreshToken(rawToken);
                        if (response != null && response.getAccessToken() != null) {
                            successes.incrementAndGet();
                        }
                    } catch (UnauthorizedException ex) {
                        unauthorized.incrementAndGet();
                    } catch (Throwable t) {
                        synchronized (unexpected) {
                            unexpected.add(t);
                        }
                    }
                    return null;
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(unexpected).isEmpty();
        assertThat(successes.get()).isEqualTo(1);
        assertThat(unauthorized.get()).isEqualTo(threads - 1);
    }

    @Test
    void disabledUserExistingAccessTokenIsRejectedAndLogoutDenylistsJti() throws Exception {
        User user = createUser(true, true);
        String accessToken = jwtTokenProvider.generateToken(user.getId(), user.getTokenVersion());

        mockMvc.perform(get("/api/user").header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk());

        user.setEnabled(false);
        userRepository.saveAndFlush(user);

        mockMvc.perform(get("/api/user").header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isUnauthorized());

        user.setEnabled(true);
        userRepository.saveAndFlush(user);
        String freshToken = jwtTokenProvider.generateToken(user.getId(), user.getTokenVersion());
        mockMvc.perform(get("/api/user").header("Authorization", "Bearer " + freshToken))
                .andExpect(status().isOk());

        authService.logout(null, freshToken);

        mockMvc.perform(get("/api/user").header("Authorization", "Bearer " + freshToken))
                .andExpect(status().isUnauthorized());
    }

    private User createUser(boolean enabled, boolean emailVerified) {
        return userRepository.saveAndFlush(User.builder()
                .email("user-" + UUID.randomUUID() + "@example.com")
                .passwordHash(passwordEncoder.encode("Password123!"))
                .enabled(enabled)
                .emailVerified(emailVerified)
                .role(UserRole.INSTITUTIONAL_USER)
                .tokenVersion(0L)
                .build());
    }

    private RefreshToken saveRefreshToken(User user, String rawToken, UUID familyId, Instant expiry) {
        Instant now = Instant.now(clock);
        return refreshTokenRepository.saveAndFlush(RefreshToken.builder()
                .user(user)
                .tokenHash(JwtTokenProvider.hashToken(rawToken))
                .familyId(familyId)
                .expiryDate(expiry)
                .createdAt(now)
                .build());
    }

    private String hmacHex(String email, OtpPurpose purpose, String rawCode) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(otpProperties.hashPepper().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(
                (email + ":" + purpose.name() + ":" + rawCode).getBytes(StandardCharsets.UTF_8)));
    }

    private void runConcurrently(int threads, ThrowingAction action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        action.run();
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    return null;
                }));
            }
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @FunctionalInterface
    private interface ThrowingAction {
        void run() throws Exception;
    }
}
