package com.javaguy.nhx.service.auth;

import com.javaguy.nhx.config.properties.OtpProperties;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.TooManyRequestsException;
import com.javaguy.nhx.exception.custom.UnauthorizedException;
import com.javaguy.nhx.model.entity.Otp;
import com.javaguy.nhx.model.enums.OtpPurpose;
import com.javaguy.nhx.repository.OtpRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import com.javaguy.nhx.util.OtpGenerator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

@Service
@Slf4j
public class OtpService {

    private final OtpRepository otpRepository;
    private final OtpProperties otpProperties;
    private final Clock clock;
    private final NotificationOutboxService notificationOutboxService;
    private final TransactionTemplate sendTransactionTemplate;
    private final TransactionTemplate consumeTransactionTemplate;

    public OtpService(OtpRepository otpRepository,
                      OtpProperties otpProperties,
                      Clock clock,
                      NotificationOutboxService notificationOutboxService,
                      PlatformTransactionManager transactionManager) {
        this.otpRepository = otpRepository;
        this.otpProperties = otpProperties;
        this.clock = clock;
        this.notificationOutboxService = notificationOutboxService;
        this.sendTransactionTemplate = new TransactionTemplate(transactionManager);
        this.consumeTransactionTemplate = new TransactionTemplate(transactionManager);
        this.consumeTransactionTemplate.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public void sendOtp(String email) {
        sendOtp(email, OtpPurpose.EMAIL_VERIFICATION);
    }

    public void sendPasswordResetOtp(String email) {
        sendOtp(email, OtpPurpose.PASSWORD_RESET);
    }

    public void sendOtp(String email, OtpPurpose purpose) {
        Objects.requireNonNull(purpose, "purpose must not be null");
        String normalizedEmail = normalizeEmail(email);

        sendTransactionTemplate.executeWithoutResult(status -> {
            Instant now = Instant.now(clock);

            otpRepository.findTopByEmailAndPurposeOrderByCreatedAtDesc(normalizedEmail, purpose)
                    .ifPresent(latest -> {
                        if (latest.getCreatedAt() != null
                                && Duration.between(latest.getCreatedAt(), now)
                                .compareTo(otpProperties.resendCooldown()) < 0) {
                            throw new TooManyRequestsException("Please wait before requesting another code");
                        }
                    });

            if (otpProperties.maxPerHour() > 0) {
                long recentCount = otpRepository.countByEmailAndPurposeAndCreatedAtAfter(
                        normalizedEmail, purpose, now.minus(Duration.ofHours(1)));
                if (recentCount >= otpProperties.maxPerHour()) {
                    throw new TooManyRequestsException("Too many codes requested. Please try again later");
                }
            }

            String rawCode = OtpGenerator.generateOtp();
            otpRepository.markUnusedAsUsed(normalizedEmail, purpose, now);

            Otp otp = Otp.builder()
                    .email(normalizedEmail)
                    .codeHash(hashOtp(normalizedEmail, purpose, rawCode))
                    .purpose(purpose)
                    .expiryTime(now.plus(otpProperties.expiry()))
                    .used(false)
                    .attemptCount(0)
                    .maxAttempts(otpProperties.maxAttempts())
                    .createdAt(now)
                    .build();
            Otp saved = otpRepository.save(otp);
            UUID otpId = saved != null && saved.getId() != null ? saved.getId() : otp.getId();
            if (otpId == null) {
                otpId = UUID.randomUUID();
            }

            long expiryMinutes = otpProperties.expiry().toMinutes();
            notificationOutboxService.enqueueOtp(normalizedEmail, rawCode, expiryMinutes, purpose, "otp:" + otpId);
            log.info("OTP queued purpose={} expiryMinutes={}", purpose, expiryMinutes);
        });
    }

    public void consumeOtp(String email, OtpPurpose purpose, String rawCode) {
        Objects.requireNonNull(purpose, "purpose must not be null");
        String normalizedEmail = normalizeEmail(email);

        Boolean consumed = consumeTransactionTemplate.execute(status -> {
            Instant now = Instant.now(clock);
            Otp otp = otpRepository.findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(
                    normalizedEmail, purpose).orElse(null);

            if (otp == null || rawCode == null) {
                return false;
            }

            if (otp.isUsed() || !otp.getExpiryTime().isAfter(now) || otp.getAttemptCount() >= otp.getMaxAttempts()) {
                otp.setUsed(true);
                otpRepository.save(otp);
                return false;
            }

            otp.setAttemptCount(otp.getAttemptCount() + 1);
            String expectedHash = hashOtp(normalizedEmail, purpose, rawCode);
            boolean matches = otp.getCodeHash() != null && MessageDigest.isEqual(
                    expectedHash.getBytes(StandardCharsets.US_ASCII),
                    otp.getCodeHash().getBytes(StandardCharsets.US_ASCII));

            if (!matches) {
                if (otp.getAttemptCount() >= otp.getMaxAttempts()) {
                    otp.setUsed(true);
                }
                otpRepository.save(otp);
                return false;
            }

            otp.setUsed(true);
            otp.setUsedAt(now);
            otpRepository.save(otp);
            otpRepository.markUnusedAsUsed(normalizedEmail, purpose, now);
            return true;
        });

        if (!Boolean.TRUE.equals(consumed)) {
            throw new UnauthorizedException("Invalid or expired OTP");
        }
    }

    public void invalidateAllUnusedOtps(String email) {
        String normalizedEmail = normalizeEmail(email);
        sendTransactionTemplate.executeWithoutResult(status -> {
            Instant now = Instant.now(clock);
            for (OtpPurpose purpose : OtpPurpose.values()) {
                otpRepository.markUnusedAsUsed(normalizedEmail, purpose, now);
            }
        });
    }

    private String hashOtp(String normalizedEmail, OtpPurpose purpose, String rawCode) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] pepper = otpProperties.hashPepper().getBytes(StandardCharsets.UTF_8);
            mac.init(new SecretKeySpec(pepper, "HmacSHA256"));
            String payload = normalizedEmail + ":" + purpose.name() + ":" + rawCode;
            byte[] digest = mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("Unable to compute OTP hash", ex);
        }
    }

    private String normalizeEmail(String email) {
        if (email == null || email.isBlank()) {
            throw new BadRequestException("Email is required");
        }
        return email.toLowerCase(Locale.ROOT).trim();
    }
}
