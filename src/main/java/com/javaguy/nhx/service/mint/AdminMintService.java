package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.properties.SdkProperties;
import com.javaguy.nhx.exception.custom.SdkAmbiguousOutcomeException;
import com.javaguy.nhx.exception.custom.SdkDefinitiveRejectionException;
import com.javaguy.nhx.model.dto.request.AdminMintRequest;
import com.javaguy.nhx.model.dto.request.AdminTransferRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Low-level HTTP client for the external Hedera HTS SDK.
 * Money-moving POSTs never generate idempotency keys internally and never retry via Resilience4j:
 * the caller supplies the persisted deterministic operation key for the whole logical operation.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class AdminMintService {

    private final RestClient restClient;
    private final SdkProperties sdkProperties;
    private final ObjectMapper objectMapper;

    public String mint(String amount, String idempotencyKey) {
        requireText(amount, "amount");
        requireText(idempotencyKey, "idempotencyKey");
        String body = writeJson(new AdminMintRequest(amount));
        return post("/api/mint", body, idempotencyKey);
    }

    public String transfer(String amount, String targetAccountId, String idempotencyKey) {
        requireText(amount, "amount");
        requireText(targetAccountId, "targetAccountId");
        requireText(idempotencyKey, "idempotencyKey");
        String body = writeJson(new AdminTransferRequest(amount, targetAccountId));
        return post("/api/token/transfer", body, idempotencyKey);
    }

    public SdkOperationStatus getOperationStatus(String idempotencyKey) {
        requireText(idempotencyKey, "idempotencyKey");
        String encodedKey = UriUtils.encodePathSegment(idempotencyKey, StandardCharsets.UTF_8);
        String path = sdkProperties.statusPath().replace("{key}", encodedKey);
        String url = joinUrl(sdkProperties.url(), path);

        String rawBody;
        try {
            rawBody = restClient.get()
                    .uri(url)
                    .header("Origin", sdkProperties.url())
                    .header("Authorization", "Bearer " + sdkProperties.sdkApiKey())
                    .retrieve()
                    .body(String.class);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 404) {
                return SdkOperationStatus.notFoundStatus();
            }
            throw new SdkDefinitiveRejectionException(e.getStatusCode().value(),
                    "SDK status lookup rejected with HTTP " + e.getStatusCode().value(), e);
        } catch (HttpServerErrorException e) {
            throw new SdkAmbiguousOutcomeException(e.getStatusCode().value(),
                    "SDK status lookup failed with HTTP " + e.getStatusCode().value(), e);
        } catch (ResourceAccessException e) {
            throw new SdkAmbiguousOutcomeException("SDK status lookup network error", e);
        } catch (RestClientException e) {
            throw new SdkAmbiguousOutcomeException("SDK status lookup client error", e);
        }

        if (rawBody == null || rawBody.isBlank()) {
            return new SdkOperationStatus(false, false, "UNKNOWN", null, null, rawBody);
        }
        try {
            JsonNode root = objectMapper.readTree(rawBody);
            if (root == null || !root.isObject()) {
                return new SdkOperationStatus(false, false, "UNKNOWN", null, null,
                        MintConventions.truncate(rawBody, 2000));
            }
            String statusText = firstText(root, "status", "operationStatus", "state");
            String txId = extractTransactionId(root);
            BigDecimal amount = extractAmount(root);
            return new SdkOperationStatus(true, false,
                    statusText != null ? statusText.trim().toUpperCase(java.util.Locale.ROOT) : "UNKNOWN",
                    txId, amount, MintConventions.truncate(rawBody, 2000));
        } catch (JacksonException e) {
            return new SdkOperationStatus(false, false, "UNKNOWN", null, null,
                    MintConventions.truncate(rawBody, 2000));
        }
    }

    private String post(String path, String jsonBody, String idempotencyKey) {
        String url = joinUrl(sdkProperties.url(), path);
        try {
            return restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Origin", sdkProperties.url())
                    .header("Authorization", "Bearer " + sdkProperties.sdkApiKey())
                    .header("Idempotency-Key", idempotencyKey)
                    .header("X-Request-ID", idempotencyKey)
                    .body(jsonBody)
                    .retrieve()
                    .body(String.class);
        } catch (HttpClientErrorException e) {
            log.warn("SDK rejected POST {} with HTTP {}", path, e.getStatusCode().value());
            throw new SdkDefinitiveRejectionException(e.getStatusCode().value(),
                    "SDK rejected operation with HTTP " + e.getStatusCode().value(), e);
        } catch (HttpServerErrorException e) {
            log.warn("SDK ambiguous 5xx on POST {} with HTTP {}", path, e.getStatusCode().value());
            throw new SdkAmbiguousOutcomeException(e.getStatusCode().value(),
                    "SDK returned HTTP " + e.getStatusCode().value(), e);
        } catch (ResourceAccessException e) {
            log.warn("SDK ambiguous network outcome on POST {} ({})", path,
                    e.getCause() != null ? e.getCause().getClass().getSimpleName() : e.getClass().getSimpleName());
            throw new SdkAmbiguousOutcomeException("SDK network timeout or connection error", e);
        } catch (RestClientException e) {
            log.warn("SDK ambiguous client exception on POST {} ({})", path, e.getClass().getSimpleName());
            throw new SdkAmbiguousOutcomeException("SDK client error after request dispatch", e);
        }
    }

    private String writeJson(Object payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Failed to serialize SDK request payload", e);
        }
    }

    private static String joinUrl(String base, String path) {
        String b = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
        String p = path.startsWith("/") ? path : "/" + path;
        return b + p;
    }

    private static void requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }

    static String extractTransactionId(JsonNode root) {
        return firstText(root, "transactionId", "transaction_id", "hash", "txHash", "transactionHash");
    }

    static BigDecimal extractAmount(JsonNode root) {
        String raw = firstText(root, "amount", "tokenAmount", "tokensAmount");
        if (raw == null) {
            return null;
        }
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String firstText(JsonNode root, String... fields) {
        for (String field : fields) {
            JsonNode node = root.get(field);
            if (node != null && !node.isNull()) {
                String text = node.asText();
                if (text != null && !text.isBlank()) {
                    return text.trim();
                }
            }
        }
        return null;
    }

}
