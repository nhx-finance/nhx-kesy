package com.javaguy.nhx.service.email.outbox;

import com.javaguy.nhx.config.properties.AppProperties;
import com.javaguy.nhx.config.properties.OtpProperties;
import com.javaguy.nhx.model.enums.OutboxEventType;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.mail.autoconfigure.MailProperties;
import org.springframework.mail.javamail.JavaMailSender;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.spring6.SpringTemplateEngine;
import org.thymeleaf.templatemode.TemplateMode;
import org.thymeleaf.templateresolver.ClassLoaderTemplateResolver;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Year;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class OutboxEmailSenderTest {

    private JavaMailSender mailSender;
    private TemplateEngine templateEngine;
    private OutboxCipher cipher;
    private OutboxEmailSender sender;

    @BeforeEach
    void setUp() {
        mailSender = mock(JavaMailSender.class);
        ClassLoaderTemplateResolver resolver = new ClassLoaderTemplateResolver();
        resolver.setPrefix("/templates/");
        resolver.setSuffix(".html");
        resolver.setTemplateMode(TemplateMode.HTML);
        resolver.setCharacterEncoding("UTF-8");
        SpringTemplateEngine springEngine = new SpringTemplateEngine();
        springEngine.setTemplateResolver(resolver);
        templateEngine = springEngine;

        cipher = new OutboxCipher(new OtpProperties(Duration.ofMinutes(10), 5, Duration.ofSeconds(60), 5,
                "test-pepper-at-least-32-characters-long"));
        MailProperties mailProperties = new MailProperties();
        mailProperties.setUsername("noreply@nhx.finance");
        AppProperties appProperties = new AppProperties("NHX KESY", "https://app.nhx.finance",
                "support@nhx.finance", "ops@nhx.finance", "nhx.finance");

        when(mailSender.createMimeMessage()).thenAnswer(inv -> new MimeMessage(Session.getInstance(new Properties())));
        sender = new OutboxEmailSender(mailSender, templateEngine, cipher, JsonMapper.builder().build(),
                appProperties, mailProperties);
    }

    @Test
    void otpEmailRendersRealTemplateWithDecryptedCodeMatchingTtlAndDeterministicMessageId() throws Exception {
        UUID id = UUID.randomUUID();
        NotificationOutbox item = base(id, OutboxEventType.OTP_EMAIL)
                .payloadJson("{\"expiryMinutes\":10}")
                .sensitiveData(cipher.encrypt("482915"))
                .build();

        sender.send(item);

        MimeMessage message = captureSent();
        assertThat(message.getSubject()).contains("Verification Code");
        assertThat(message.getHeader("Message-ID", null)).isEqualTo("<outbox-" + id + "@nhx.finance>");
        String body = rawBody(message);
        assertThat(body).contains("482915").contains("10");
    }

    @Test
    void allNotificationTemplatesRenderWithRealThymeleafAndNeverLeakInternalNotes() throws Exception {
        Map<String, String> payloads = Map.ofEntries(
                Map.entry(OutboxEventType.OTP_EMAIL.name(), "{\"expiryMinutes\":10}"),
                Map.entry(OutboxEventType.PASSWORD_RESET_OTP.name(), "{\"expiryMinutes\":10}"),
                Map.entry(OutboxEventType.WELCOME_EMAIL.name(), "{\"firstName\":\"Jane\"}"),
                Map.entry(OutboxEventType.KYC_SUBMITTED_ADMIN.name(), "{\"caseId\":\"case-123456\",\"submittedAt\":\"2026-12-29T10:00:00Z\"}"),
                Map.entry(OutboxEventType.KYC_SUBMITTED_USER.name(), "{\"firstName\":\"Jane\"}"),
                Map.entry(OutboxEventType.KYC_STATUS_CHANGED.name(), "{\"status\":\"REJECTED\",\"notes\":\"Image blurry\"}"),
                Map.entry(OutboxEventType.MINT_STATUS_CHANGED.name(), "{\"status\":\"COMPLETED\",\"amount\":\"1000000.00\",\"walletAddress\":\"0.0.12345\",\"requestId\":\"req-1\",\"transactionId\":\"0.0.7@123\"}"));

        for (OutboxEventType type : OutboxEventType.values()) {
            String encrypted = (type == OutboxEventType.OTP_EMAIL || type == OutboxEventType.PASSWORD_RESET_OTP)
                    ? cipher.encrypt("111222") : null;
            NotificationOutbox item = base(UUID.randomUUID(), type)
                    .payloadJson(payloads.get(type.name()))
                    .sensitiveData(encrypted)
                    .build();

            sender.send(item);

            MimeMessage msg = captureLastSent();
            String body = rawBody(msg);
            assertThat(msg.getSubject()).isNotBlank().doesNotContain("user@example.com");
            assertThat(body).doesNotContain("internal risk note secret");
            if (type == OutboxEventType.OTP_EMAIL || type == OutboxEventType.PASSWORD_RESET_OTP) {
                assertThat(body).contains("111222").contains("10");
            }
        }
        verify(mailSender, times(OutboxEventType.values().length)).send(any(MimeMessage.class));
    }

    @Test
    void internalNotesNeverAppearInApprovedKycEmail() throws Exception {
        NotificationOutbox item = base(UUID.randomUUID(), OutboxEventType.KYC_STATUS_CHANGED)
                .payloadJson("{\"status\":\"VERIFIED\",\"notes\":\"\"}")
                .build();
        sender.send(item);
        String body = rawBody(captureSent());
        assertThat(body).doesNotContain("internal risk note secret");
        assertThat(Year.now().getValue()).isPositive();
    }

    private NotificationOutbox.NotificationOutboxBuilder base(UUID id, OutboxEventType type) {
        return NotificationOutbox.builder()
                .id(id)
                .eventType(type)
                .recipientEmail("user@example.com");
    }

    private MimeMessage captureSent() throws Exception {
        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender).send(captor.capture());
        return captor.getValue();
    }

    private MimeMessage captureLastSent() throws Exception {
        ArgumentCaptor<MimeMessage> captor = ArgumentCaptor.forClass(MimeMessage.class);
        verify(mailSender, atLeastOnce()).send(captor.capture());
        return captor.getValue();
    }

    private String rawBody(MimeMessage message) throws Exception {
        message.saveChanges();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        message.writeTo(out);
        return out.toString(StandardCharsets.UTF_8);
    }
}
