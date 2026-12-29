package com.javaguy.nhx.service.email.outbox;

import com.javaguy.nhx.config.properties.AppProperties;
import com.javaguy.nhx.model.enums.OutboxEventType;
import jakarta.mail.MessagingException;
import jakarta.mail.internet.MimeMessage;
import org.springframework.boot.mail.autoconfigure.MailProperties;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.mail.javamail.MimeMessageHelper;
import org.springframework.stereotype.Component;
import org.thymeleaf.TemplateEngine;
import org.thymeleaf.context.Context;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Year;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;

@Component
public class OutboxEmailSender {

    private final JavaMailSender mailSender;
    private final TemplateEngine templateEngine;
    private final OutboxCipher cipher;
    private final ObjectMapper objectMapper;
    private final AppProperties appProperties;
    private final String fromAddress;

    public OutboxEmailSender(JavaMailSender mailSender, TemplateEngine templateEngine, OutboxCipher cipher,
                             ObjectMapper objectMapper, AppProperties appProperties,
                             MailProperties mailProperties) {
        this.mailSender = mailSender;
        this.templateEngine = templateEngine;
        this.cipher = cipher;
        this.objectMapper = objectMapper;
        this.appProperties = appProperties;
        String configuredFrom = mailProperties.getUsername();
        this.fromAddress = configuredFrom == null || configuredFrom.isBlank() ? "no-reply@nhx.finance" : configuredFrom;
    }

    public void send(NotificationOutbox item) throws MessagingException {
        Map<String, Object> vars = readVariables(item.getPayloadJson());
        vars.putIfAbsent("appName", appProperties.name());
        vars.putIfAbsent("supportEmail", appProperties.supportEmail());
        vars.putIfAbsent("currentYear", Year.now(ZoneOffset.UTC).getValue());
        vars.putIfAbsent("dashboardUrl", appProperties.baseUrl() + "/dashboard");
        vars.putIfAbsent("mintsUrl", appProperties.baseUrl() + "/dashboard/mints");
        vars.putIfAbsent("adminPortalUrl", appProperties.baseUrl() + "/admin/kyc");
        vars.putIfAbsent("firstName", "there");
        vars.putIfAbsent("status", "");

        TemplateSelection selection = select(item, vars);
        if (selection == null) {
            throw new IllegalArgumentException("Unsupported outbox event: " + item.getEventType());
        }
        if (item.getSensitiveData() != null) {
            vars.put("otp", cipher.decrypt(item.getSensitiveData()));
        }

        String html = templateEngine.process(selection.template(), new Context(java.util.Locale.ENGLISH, vars));
        MimeMessage message = mailSender.createMimeMessage();
        MimeMessageHelper helper = new MimeMessageHelper(message, true, "UTF-8");
        helper.setFrom(fromAddress);
        helper.setTo(item.getRecipientEmail());
        helper.setSubject(selection.subject());
        helper.setText(html, true);
        message.setHeader("Message-ID", "<outbox-" + item.getId() + "@nhx.finance>");
        mailSender.send(message);
    }

    private TemplateSelection select(NotificationOutbox item, Map<String, Object> vars) {
        OutboxEventType type = item.getEventType();
        String appName = appProperties.name();
        if (type == OutboxEventType.OTP_EMAIL) {
            return new TemplateSelection("email-otp", "Your " + appName + " Verification Code");
        }
        if (type == OutboxEventType.PASSWORD_RESET_OTP) {
            return new TemplateSelection("email-password-reset", "Reset Your " + appName + " Password");
        }
        if (type == OutboxEventType.WELCOME_EMAIL) {
            return new TemplateSelection("email-welcome", "Welcome to " + appName);
        }
        if (type == OutboxEventType.KYC_SUBMITTED_ADMIN) {
            String ref = String.valueOf(vars.getOrDefault("caseId", vars.getOrDefault("kycId", "new")));
            String shortRef = ref.length() > 8 ? ref.substring(0, 8) : ref;
            return new TemplateSelection("email-admin-kyc-submission", "KYC review requested - case " + shortRef);
        }
        if (type == OutboxEventType.KYC_SUBMITTED_USER) {
            return new TemplateSelection("email-kyc-submitted", "KYC Documents Received");
        }
        if (type == OutboxEventType.KYC_STATUS_CHANGED) {
            String status = String.valueOf(vars.getOrDefault("status", ""));
            return switch (status) {
                case "VERIFIED" -> new TemplateSelection("email-kyc-approved", "KYC Verification Approved");
                case "REJECTED" -> new TemplateSelection("email-kyc-rejected", "KYC Verification - Action Required");
                case "SUBMITTED" -> new TemplateSelection("email-kyc-submitted", "KYC Documents Received");
                default -> new TemplateSelection("email-kyc-update", "KYC Status Update");
            };
        }
        if (type == OutboxEventType.MINT_STATUS_CHANGED) {
            String status = String.valueOf(vars.getOrDefault("status", ""));
            return switch (status) {
                case "REQUESTED", "PAYMENT_PENDING" ->
                        new TemplateSelection("email-mint-pending", "Mint Payment Pending");
                case "PAYMENT_CONFIRMED", "APPROVED" ->
                        new TemplateSelection("email-mint-confirmed", "Payment Confirmed - Mint Processing");
                case "MINT_SUBMITTED", "MINT_CONFIRMED", "TRANSFER_SUBMITTED" ->
                        new TemplateSelection("email-mint-minted", "KESY Tokens Minting / Settlement Update");
                case "COMPLETED" -> new TemplateSelection("email-mint-transferred", "KESY Tokens Transferred");
                case "FAILED", "REJECTED" -> new TemplateSelection("email-mint-failed", "Mint Request Update");
                default -> new TemplateSelection("email-mint-confirmed", "Mint Status Update");
            };
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readVariables(String json) {
        try {
            Map<?, ?> raw = objectMapper.readValue(json, Map.class);
            Map<String, Object> result = new HashMap<>();
            raw.forEach((k, v) -> result.put(String.valueOf(k), v));
            return result;
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Invalid outbox payload JSON", e);
        }
    }

    private record TemplateSelection(String template, String subject) {
    }

}
