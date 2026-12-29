package com.javaguy.nhx.service.email.outbox;

import com.javaguy.nhx.config.properties.AppProperties;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.OtpPurpose;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.model.enums.OutboxStatus;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class NotificationOutboxService {

    private final NotificationOutboxRepository repository;
    private final OutboxCipher cipher;
    private final AppProperties appProperties;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    @Transactional
    public void enqueueOtp(String email, String otpCode, long expiryMinutes, OtpPurpose purpose, String dedupeKey) {
        OutboxEventType type = purpose == OtpPurpose.PASSWORD_RESET
                ? OutboxEventType.PASSWORD_RESET_OTP
                : OutboxEventType.OTP_EMAIL;
        insert(type, email.toLowerCase(java.util.Locale.ROOT).trim(), Map.of("expiryMinutes", expiryMinutes),
                cipher.encrypt(otpCode), dedupeKey);
    }

    @Transactional
    public void enqueueForUser(User user, OutboxEventType eventType, Map<String, Object> variables, String dedupeKey) {
        insert(eventType, user.getEmail(), variables, null, dedupeKey);
    }

    @Transactional
    public void enqueueForEmail(String recipientEmail, OutboxEventType eventType,
                                Map<String, Object> variables, String dedupeKey) {
        insert(eventType, recipientEmail, variables, null, dedupeKey);
    }

    @Transactional
    public void enqueueForAdmin(OutboxEventType eventType, Map<String, Object> variables, String dedupeKey) {
        if (appProperties.adminEmail() == null || appProperties.adminEmail().isBlank()) {
            log.warn("Admin notification skipped: admin recipient is not configured, type={}", eventType);
            return;
        }
        insert(eventType, appProperties.adminEmail().trim(), variables, null, dedupeKey);
    }

    private void insert(OutboxEventType type, String recipient, Map<String, Object> variables,
                        String encryptedPayload, String dedupeKey) {
        if (recipient == null || recipient.isBlank()) {
            return;
        }
        if (dedupeKey != null && repository.existsByEventTypeAndDedupeKey(type, dedupeKey)) {
            return;
        }
        Instant now = Instant.now(clock);
        repository.save(NotificationOutbox.builder()
                .eventType(type)
                .recipientEmail(recipient.trim())
                .payloadJson(writeJson(variables == null ? Map.of() : variables))
                .sensitiveData(encryptedPayload)
                .dedupeKey(dedupeKey != null ? dedupeKey : type.name() + ":" + java.util.UUID.randomUUID())
                .status(OutboxStatus.PENDING)
                .attempts(0)
                .maxAttempts(8)
                .nextAttemptAt(now)
                .createdAt(now)
                .version(0L)
                .build());
    }

    private String writeJson(Map<String, Object> value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Notification variables are not serializable", e);
        }
    }
}
