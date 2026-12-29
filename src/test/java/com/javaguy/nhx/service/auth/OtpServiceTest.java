package com.javaguy.nhx.service.auth;

import com.javaguy.nhx.config.properties.OtpProperties;
import com.javaguy.nhx.exception.custom.TooManyRequestsException;
import com.javaguy.nhx.exception.custom.UnauthorizedException;
import com.javaguy.nhx.model.entity.Otp;
import com.javaguy.nhx.model.enums.OtpPurpose;
import com.javaguy.nhx.repository.OtpRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import com.javaguy.nhx.util.OtpGenerator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class OtpServiceTest {

    private static final String EMAIL = "user@example.com";
    private static final String CODE = "123456";
    private static final Instant NOW = Instant.parse("2026-12-29T10:00:00Z");

    @Mock
    private OtpRepository otpRepository;
    @Mock
    private NotificationOutboxService notificationOutboxService;
    @Mock
    private PlatformTransactionManager transactionManager;

    private OtpService otpService;
    private OtpProperties properties;
    private MockedStatic<OtpGenerator> otpGeneratorMock;

    @BeforeEach
    void setUp() {
        properties = new OtpProperties(Duration.ofMinutes(10), 5, Duration.ofSeconds(60), 5,
                "test-pepper-32-bytes-minimum-value-12345");
        lenient().when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenAnswer(invocation -> new SimpleTransactionStatus());
        lenient().when(otpRepository.save(any(Otp.class))).thenAnswer(inv -> {
            Otp o = inv.getArgument(0);
            if (o.getId() == null) {
                o.setId(UUID.randomUUID());
            }
            return o;
        });
        otpGeneratorMock = mockStatic(OtpGenerator.class);
        otpGeneratorMock.when(OtpGenerator::generateOtp).thenReturn(CODE);
        otpService = new OtpService(otpRepository, properties, Clock.fixed(NOW, ZoneOffset.UTC),
                notificationOutboxService, transactionManager);
    }

    @AfterEach
    void tearDown() {
        otpGeneratorMock.close();
    }

    @Test
    void sendOtpHashesCodeSupersedesPreviousAndEnqueuesOutboxAtomicallyWithMatchingExpiry() {
        otpService.sendOtp("  User@Example.COM ", OtpPurpose.EMAIL_VERIFICATION);

        ArgumentCaptor<Otp> captor = ArgumentCaptor.forClass(Otp.class);
        verify(otpRepository).save(captor.capture());
        Otp saved = captor.getValue();

        assertThat(saved.getEmail()).isEqualTo(EMAIL);
        assertThat(saved.getCodeHash()).hasSize(64).isNotEqualTo(CODE);
        assertThat(saved.getExpiryTime()).isEqualTo(NOW.plus(Duration.ofMinutes(10)));
        assertThat(saved.isUsed()).isFalse();
        assertThat(saved.getAttemptCount()).isZero();
        assertThat(saved.getMaxAttempts()).isEqualTo(5);
        assertThat(saved.getPurpose()).isEqualTo(OtpPurpose.EMAIL_VERIFICATION);

        InOrder order = inOrder(otpRepository, notificationOutboxService);
        order.verify(otpRepository).markUnusedAsUsed(EMAIL, OtpPurpose.EMAIL_VERIFICATION, NOW);
        order.verify(otpRepository).save(any(Otp.class));
        order.verify(notificationOutboxService).enqueueOtp(eq(EMAIL), eq(CODE), eq(10L),
                eq(OtpPurpose.EMAIL_VERIFICATION), eq("otp:" + saved.getId()));

        verify(transactionManager, never()).rollback(any());
        verify(transactionManager).commit(any());
    }

    @Test
    void sendOtpConsumableWithOriginalCodeAndPurpose() {
        otpService.sendOtp(EMAIL, OtpPurpose.PASSWORD_RESET);
        ArgumentCaptor<Otp> captor = ArgumentCaptor.forClass(Otp.class);
        verify(otpRepository).save(captor.capture());
        Otp saved = captor.getValue();

        when(otpRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(EMAIL, OtpPurpose.PASSWORD_RESET))
                .thenAnswer(inv -> saved.isUsed() ? Optional.empty() : Optional.of(saved));

        assertThatCode(() -> otpService.consumeOtp(EMAIL, OtpPurpose.PASSWORD_RESET, CODE)).doesNotThrowAnyException();
        assertThat(saved.isUsed()).isTrue();
        assertThat(saved.getUsedAt()).isEqualTo(NOW);

        assertThatThrownBy(() -> otpService.consumeOtp(EMAIL, OtpPurpose.PASSWORD_RESET, CODE))
                .isInstanceOf(UnauthorizedException.class);
    }

    @Test
    void resendCooldownThrowsTooManyRequestsWithoutInsertingOrEnqueueing() {
        Otp recent = Otp.builder().email(EMAIL).purpose(OtpPurpose.EMAIL_VERIFICATION)
                .createdAt(NOW.minusSeconds(30)).build();
        when(otpRepository.findTopByEmailAndPurposeOrderByCreatedAtDesc(EMAIL, OtpPurpose.EMAIL_VERIFICATION))
                .thenReturn(Optional.of(recent));

        assertThatThrownBy(() -> otpService.sendOtp(EMAIL))
                .isInstanceOf(TooManyRequestsException.class);

        verify(otpRepository, never()).save(any());
        verifyNoInteractions(notificationOutboxService);
        verify(transactionManager).rollback(any());
    }

    @Test
    void hourlyLimitThrowsTooManyRequests() {
        Otp older = Otp.builder().email(EMAIL).purpose(OtpPurpose.PASSWORD_RESET)
                .createdAt(NOW.minusSeconds(3600)).build();
        when(otpRepository.findTopByEmailAndPurposeOrderByCreatedAtDesc(EMAIL, OtpPurpose.PASSWORD_RESET))
                .thenReturn(Optional.of(older));
        when(otpRepository.countByEmailAndPurposeAndCreatedAtAfter(
                eq(EMAIL), eq(OtpPurpose.PASSWORD_RESET), any(Instant.class))).thenReturn(5L);

        assertThatThrownBy(() -> otpService.sendPasswordResetOtp(EMAIL))
                .isInstanceOf(TooManyRequestsException.class);

        verify(otpRepository, never()).save(any());
        verifyNoInteractions(notificationOutboxService);
    }

    @Test
    void wrongAttemptsIncrementAndCommitWithoutRollbackAndMaxAttemptsDisablesCode() {
        Otp stored = activeOtp(OtpPurpose.EMAIL_VERIFICATION, CODE);
        when(otpRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(EMAIL, OtpPurpose.EMAIL_VERIFICATION))
                .thenAnswer(inv -> stored.isUsed() ? Optional.empty() : Optional.of(stored));

        for (int i = 1; i <= 5; i++) {
            assertThatThrownBy(() -> otpService.consumeOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION, "999999"))
                    .isInstanceOf(UnauthorizedException.class);
            assertThat(stored.getAttemptCount()).isEqualTo(i);
        }
        assertThat(stored.isUsed()).isTrue();

        assertThatThrownBy(() -> otpService.consumeOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION, CODE))
                .isInstanceOf(UnauthorizedException.class);
        verify(transactionManager, times(6)).commit(any());
        verify(transactionManager, never()).rollback(any());
    }

    @Test
    void wrongAttemptIncrementsSurviveThrownUnauthorized() {
        Otp stored = activeOtp(OtpPurpose.EMAIL_VERIFICATION, CODE);
        when(otpRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(EMAIL, OtpPurpose.EMAIL_VERIFICATION))
                .thenReturn(Optional.of(stored));

        assertThatThrownBy(() -> otpService.consumeOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION, "000000"))
                .isInstanceOf(UnauthorizedException.class);

        assertThat(stored.getAttemptCount()).isEqualTo(1);
        assertThat(stored.isUsed()).isFalse();
        verify(transactionManager).commit(any());
        verify(transactionManager, never()).rollback(any());
    }

    @Test
    void expiredOtpIsConsumedAndRejectedWithCommittedTransaction() {
        Otp stored = activeOtp(OtpPurpose.EMAIL_VERIFICATION, CODE);
        stored.setExpiryTime(NOW.minusSeconds(1));
        when(otpRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(EMAIL, OtpPurpose.EMAIL_VERIFICATION))
                .thenReturn(Optional.of(stored));

        assertThatThrownBy(() -> otpService.consumeOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION, CODE))
                .isInstanceOf(UnauthorizedException.class);

        assertThat(stored.isUsed()).isTrue();
        verify(transactionManager).commit(any());
        verify(transactionManager, never()).rollback(any());
    }

    @Test
    void passwordResetOtpCannotBeConsumedForEmailVerificationEvenIfRowReturned() {
        Otp resetOtp = activeOtp(OtpPurpose.PASSWORD_RESET, CODE);
        when(otpRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(EMAIL, OtpPurpose.EMAIL_VERIFICATION))
                .thenReturn(Optional.empty());
        when(otpRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(EMAIL, OtpPurpose.PASSWORD_RESET))
                .thenReturn(Optional.of(resetOtp));

        assertThatThrownBy(() -> otpService.consumeOtp(EMAIL, OtpPurpose.EMAIL_VERIFICATION, CODE))
                .isInstanceOf(UnauthorizedException.class);
        assertThat(resetOtp.getAttemptCount()).isZero();
        assertThat(resetOtp.isUsed()).isFalse();

        resetOtp.setCodeHash(activeOtp(OtpPurpose.EMAIL_VERIFICATION, CODE).getCodeHash());
        assertThatThrownBy(() -> otpService.consumeOtp(EMAIL, OtpPurpose.PASSWORD_RESET, CODE))
                .isInstanceOf(UnauthorizedException.class);
        assertThat(resetOtp.getAttemptCount()).isEqualTo(1);
        assertThat(resetOtp.isUsed()).isFalse();
    }

    @Test
    void publicTwoArgVerifyOtpDoesNotExist() {
        assertThat(java.util.Arrays.stream(OtpService.class.getMethods())
                .filter(m -> m.getName().equals("verifyOtp"))).isEmpty();
    }

    @Test
    void invalidateAllUnusedOtpsMarksBothPurposes() {
        otpService.invalidateAllUnusedOtps(" User@Example.com ");
        verify(otpRepository).markUnusedAsUsed(EMAIL, OtpPurpose.EMAIL_VERIFICATION, NOW);
        verify(otpRepository).markUnusedAsUsed(EMAIL, OtpPurpose.PASSWORD_RESET, NOW);
    }

    private Otp activeOtp(OtpPurpose purpose, String rawCode) {
        try {
            javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(properties.hashPepper().getBytes(java.nio.charset.StandardCharsets.UTF_8), "HmacSHA256"));
            String hash = java.util.HexFormat.of().formatHex(
                    mac.doFinal((EMAIL + ":" + purpose.name() + ":" + rawCode).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
            return Otp.builder()
                    .id(UUID.randomUUID())
                    .email(EMAIL)
                    .codeHash(hash)
                    .purpose(purpose)
                    .expiryTime(NOW.plus(Duration.ofMinutes(10)))
                    .used(false)
                    .attemptCount(0)
                    .maxAttempts(5)
                    .createdAt(NOW)
                    .build();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
