package com.javaguy.nhx.controller;

import com.javaguy.nhx.config.properties.MintProperties;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ServiceUnavailableException;
import com.javaguy.nhx.exception.custom.UnauthorizedException;
import com.javaguy.nhx.model.dto.request.ConfirmMintPaymentRequest;
import com.javaguy.nhx.model.dto.request.PaymentWebhookRequest;
import com.javaguy.nhx.model.dto.response.MintWorkflowResponse;
import com.javaguy.nhx.service.mint.PaymentConfirmationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;

@RestController
@RequestMapping("/api/webhooks/payments")
@RequiredArgsConstructor
@Tag(name = "Payment Webhooks", description = "HMAC-authenticated automated payment confirmation callbacks")
public class PaymentWebhookController {

    private final PaymentConfirmationService paymentConfirmationService;
    private final MintProperties mintProperties;
    private final ObjectMapper objectMapper;

    @Operation(summary = "M-Pesa / payment provider confirmation webhook",
            description = "Authenticates the raw request body using HMAC-SHA256 with the configured payment webhook secret. "
                    + "Send the lowercase hex HMAC in X-Payment-Signature (optional 'sha256=' prefix accepted). "
                    + "Replaying the same providerReceipt is idempotent. Returns HTTP 200 with current mint workflow state.")
    @PostMapping("/mint")
    public ResponseEntity<MintWorkflowResponse> confirmPaymentWebhook(
            @RequestBody String rawBody,
            @Parameter(description = "Lowercase hex HMAC-SHA256 of raw body")
            @RequestHeader(value = "X-Payment-Signature", required = false) String signature) {

        String secret = mintProperties.paymentWebhookSecret();
        if (secret == null || secret.isBlank()) {
            throw new ServiceUnavailableException("Payment webhook is not configured");
        }
        if (!isValidSignature(secret, rawBody, signature)) {
            throw new UnauthorizedException("Invalid payment signature");
        }

        PaymentWebhookRequest payload;
        try {
            payload = objectMapper.readValue(rawBody, PaymentWebhookRequest.class);
        } catch (JacksonException e) {
            throw new BadRequestException("Malformed payment webhook JSON", e);
        }
        if (payload == null || payload.providerReceipt() == null || payload.providerReceipt().isBlank()
                || payload.providerReceipt().length() > 100 || payload.paidAmountKes() == null
                || payload.paymentReference() == null || payload.paymentReference().isBlank()
                || payload.paymentReference().length() > 100) {
            throw new BadRequestException("paymentReference, providerReceipt and paidAmountKes are required");
        }

        ConfirmMintPaymentRequest confirm = new ConfirmMintPaymentRequest(
                payload.paymentReference(), payload.providerReceipt().trim(),
                payload.paidAmountKes(), payload.paidAt());

        if (payload.mintId() != null) {
            return ResponseEntity.ok(MintWorkflowResponse.from(paymentConfirmationService
                    .confirmProviderPaymentById(payload.mintId(), confirm)));
        }
        return ResponseEntity.ok(MintWorkflowResponse.from(paymentConfirmationService
                .confirmProviderPaymentByReference(payload.paymentReference().trim(), confirm)));
    }

    static boolean isValidSignature(String secret, String rawBody, String signatureHeader) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            return false;
        }
        String provided = signatureHeader.trim();
        if (provided.toLowerCase(Locale.ROOT).startsWith("sha256=")) {
            provided = provided.substring(7).trim();
        }
        String expected = hmacSha256Hex(secret, rawBody);
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.US_ASCII),
                provided.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.US_ASCII));
    }

    static String hmacSha256Hex(String secret, String rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(rawBody.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 unavailable", e);
        }
    }
}
