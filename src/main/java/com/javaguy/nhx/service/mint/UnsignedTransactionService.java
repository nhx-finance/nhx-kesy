package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.MultisigProperties;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.InternalServerException;
import com.javaguy.nhx.exception.custom.ServiceUnavailableException;
import com.javaguy.nhx.model.dto.request.UnsignedTransactionRequest;
import com.javaguy.nhx.model.dto.response.UnsignedTransactionResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class UnsignedTransactionService {

    private final RestClient restClient;
    private final MultisigProperties multisigProperties;

    public UnsignedTransactionResponse createUnsignedTransaction(UnsignedTransactionRequest request) {
        String baseUrl = multisigProperties.getApi().getUrl();
        String url = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) + "/api/transactions"
                : baseUrl + "/api/transactions";
        String traceHeader = MDC.get("traceId") != null ? MDC.get("traceId") : UUID.randomUUID().toString();

        log.info("Sending createUnsignedTransaction request to {}", url);

        try {
            UnsignedTransactionResponse response = restClient.post()
                    .uri(url)
                    .contentType(MediaType.APPLICATION_JSON)
                    .header("Origin", baseUrl)
                    .header("X-Request-ID", traceHeader)
                    .body(request)
                    .retrieve()
                    .body(UnsignedTransactionResponse.class);

            log.info("Received unsigned transaction response");

            return response;

        } catch (HttpClientErrorException e) {
            log.error("Client error from multisig API (4xx) at {}: Status={}", url, e.getStatusCode());
            throw new BadRequestException("Client error while calling multisig API", e);

        } catch (HttpServerErrorException e) {
            log.error("Server error from multisig API (5xx) at {}: Status={}", url, e.getStatusCode());
            throw new InternalServerException("Server error while calling multisig API", e);

        } catch (ResourceAccessException e) {
            log.error("Network error while calling multisig API at {}: {}", url, e.getMessage());
            throw new ServiceUnavailableException("Cannot reach multisig service", e);

        } catch (Exception e) {
            log.error("Unexpected error while calling multisig API at {}: {}", url, e.getClass().getSimpleName());
            throw new InternalServerException("An unexpected error occurred with the multisig service", e);
        }
    }
}
