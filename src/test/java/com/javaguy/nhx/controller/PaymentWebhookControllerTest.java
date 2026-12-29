package com.javaguy.nhx.controller;

import com.javaguy.nhx.config.properties.MintProperties;
import com.javaguy.nhx.exception.ProblemDetailWriter;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.security.CustomUserDetailsService;
import com.javaguy.nhx.security.JwtTokenProvider;
import com.javaguy.nhx.service.mint.PaymentConfirmationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import com.javaguy.nhx.repository.RevokedAccessTokenRepository;

@WebMvcTest(controllers = PaymentWebhookController.class)
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc(addFilters = false)
class PaymentWebhookControllerTest {
    @MockitoBean private RevokedAccessTokenRepository revokedAccessTokenRepository;


    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;

    @MockitoBean private PaymentConfirmationService paymentConfirmationService;
    @MockitoBean private MintProperties mintProperties;
    @MockitoBean private ProblemDetailWriter problemWriter;
    @MockitoBean private JwtTokenProvider jwtTokenProvider;
    @MockitoBean private CustomUserDetailsService customUserDetailsService;

    private UUID mintId = UUID.randomUUID();
    private String body;

    @BeforeEach
    void setUp() {
        body = "{\"paymentReference\":\"KESY-WEB1\",\"providerReceipt\":\"MPESA-ABC123\","
                + "\"paidAmountKes\":\"1000000.00\",\"mintId\":\"" + mintId + "\"}";
        lenient().when(problemWriter.build(any(), anyString(), anyString(), anyString()))
                .thenAnswer(inv -> ProblemDetail.forStatusAndDetail(
                        (HttpStatus) inv.getArgument(0), inv.getArgument(2)));
        lenient().when(problemWriter.currentTraceId()).thenReturn("trace-webhook");
        Mint confirmed = Mint.builder().id(mintId).status(MintStatus.PAYMENT_CONFIRMED)
                .providerReceipt("MPESA-ABC123").amountKes(new BigDecimal("1000000.00")).build();
        lenient().when(paymentConfirmationService.confirmProviderPaymentById(eq(mintId), any()))
                .thenReturn(confirmed);
    }

    private String hmac(String secret, String raw) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(raw.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void blankSecretDisablesWebhookWith503AndNeverCallsService() throws Exception {
        when(mintProperties.paymentWebhookSecret()).thenReturn("");
        mockMvc.perform(post("/api/webhooks/payments/mint")
                        .contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Payment-Signature", hmac("whatever", body)))
                .andExpect(status().isServiceUnavailable());
        verifyNoInteractions(paymentConfirmationService);
    }

    @Test
    void wrongSignatureReturns401AndNeverCallsService() throws Exception {
        when(mintProperties.paymentWebhookSecret()).thenReturn("real-secret");
        mockMvc.perform(post("/api/webhooks/payments/mint")
                        .contentType(MediaType.APPLICATION_JSON).content(body)
                        .header("X-Payment-Signature", hmac("wrong-secret", body)))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/api/webhooks/payments/mint")
                        .contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(paymentConfirmationService);
    }

    @Test
    void tamperedBodyFailsHMACEvenWithSignatureOfOriginal() throws Exception {
        when(mintProperties.paymentWebhookSecret()).thenReturn("real-secret");
        String tampered = body.replace("1000000.00", "0.01");
        mockMvc.perform(post("/api/webhooks/payments/mint")
                        .contentType(MediaType.APPLICATION_JSON).content(tampered)
                        .header("X-Payment-Signature", hmac("real-secret", body)))
                .andExpect(status().isUnauthorized());
        verifyNoInteractions(paymentConfirmationService);
    }

    @Test
    void validHmacSucceedsAndRepeatedDeliveryReturns200Idempotently() throws Exception {
        when(mintProperties.paymentWebhookSecret()).thenReturn("real-secret");
        String sig = hmac("real-secret", body);

        for (int i = 0; i < 2; i++) {
            mockMvc.perform(post("/api/webhooks/payments/mint")
                            .contentType(MediaType.APPLICATION_JSON).content(body)
                            .header("X-Payment-Signature", sig))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value(MintStatus.PAYMENT_CONFIRMED.name()))
                    .andExpect(jsonPath("$.providerReceipt").value("MPESA-ABC123"));
        }
        verify(paymentConfirmationService, times(2)).confirmProviderPaymentById(eq(mintId),
                argThat(r -> "MPESA-ABC123".equals(r.providerReceipt())
                        && new BigDecimal("1000000.00").compareTo(r.paidAmountKes()) == 0));
    }
}
