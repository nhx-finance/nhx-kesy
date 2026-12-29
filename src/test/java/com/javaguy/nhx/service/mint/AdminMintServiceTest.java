package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.properties.SdkProperties;
import com.javaguy.nhx.exception.custom.SdkAmbiguousOutcomeException;
import com.javaguy.nhx.exception.custom.SdkDefinitiveRejectionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import java.net.SocketTimeoutException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.*;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;

class AdminMintServiceTest {

    private static final String KEY = "kesy-mint-6a2f3b1c-0000-1111-2222-333333333333";

    private MockRestServiceServer server;
    private AdminMintService service;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder();
        server = MockRestServiceServer.bindTo(builder).build();
        RestClient restClient = builder.build();
        SdkProperties props = new SdkProperties("http://sdk.local", "secret-sdk-key",
                Duration.ofSeconds(5), Duration.ofSeconds(20), "/api/operations/{key}", false);
        service = new AdminMintService(restClient, props, JsonMapper.builder().build());
    }

    @Test
    void mintSendsExactCallerSuppliedIdempotencyKeyAndAuthHeadersAcrossRepeatedCalls() {
        for (int i = 0; i < 2; i++) {
            server.expect(requestTo("http://sdk.local/api/mint"))
                    .andExpect(method(HttpMethod.POST))
                    .andExpect(header("Idempotency-Key", KEY))
                    .andExpect(header("X-Request-ID", KEY))
                    .andExpect(header("Authorization", "Bearer secret-sdk-key"))
                    .andExpect(header("Origin", "http://sdk.local"))
                    .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.amount").value("1000000"))
                    .andRespond(withSuccess("{\"transactionId\":\"0.0.1@123.1\"}", MediaType.APPLICATION_JSON));
        }

        String first = service.mint("1000000", KEY);
        String second = service.mint("1000000", KEY);

        assertNotNull(first);
        assertNotNull(second);
        server.verify();
    }

    @Test
    void transferSendsTargetAccountIdAndExactKey() {
        server.expect(requestTo("http://sdk.local/api/token/transfer"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("Idempotency-Key", "kesy-transfer-xyz"))
                .andExpect(jsonPath("$.amount").value("250.5"))
                .andExpect(jsonPath("$.targetAccountId").value("0.0.98765"))
                .andRespond(withSuccess("{\"transactionId\":\"tx-1\"}", MediaType.APPLICATION_JSON));

        service.transfer("250.5", "0.0.98765", "kesy-transfer-xyz");
        server.verify();
    }

    @Test
    void client4xxMapsToDefinitiveRejectionWithoutLeakingResponseBody() {
        server.expect(requestTo("http://sdk.local/api/mint"))
                .andRespond(withStatus(HttpStatus.BAD_REQUEST).body("sensitive-account-detail"));

        SdkDefinitiveRejectionException ex = assertThrows(SdkDefinitiveRejectionException.class,
                () -> service.mint("1000000", KEY));
        assertEquals(400, ex.getStatusCode());
        assertFalse(ex.getMessage().contains("sensitive-account-detail"));
    }

    @Test
    void server5xxMapsToAmbiguousOutcomeNeverDefinitiveFailure() {
        server.expect(requestTo("http://sdk.local/api/mint"))
                .andRespond(withStatus(HttpStatus.INTERNAL_SERVER_ERROR));

        assertThrows(SdkAmbiguousOutcomeException.class, () -> service.mint("1000000", KEY));
        server.verify();
    }

    @Test
    void resourceAccessTimeoutMapsToAmbiguousOutcomePreservingCause() {
        server.expect(requestTo("http://sdk.local/api/mint"))
                .andRespond(request -> {
                    throw new ResourceAccessException("Read timed out", new SocketTimeoutException("Read timed out"));
                });

        SdkAmbiguousOutcomeException ex = assertThrows(SdkAmbiguousOutcomeException.class,
                () -> service.mint("1000000", KEY));
        assertNotNull(ex.getCause());
        server.verify();
    }

    @Test
    void rawIoTimeoutMapsToAmbiguousOutcome() {
        server.expect(requestTo("http://sdk.local/api/mint"))
                .andRespond(request -> {
                    throw new SocketTimeoutException("Read timed out");
                });

        assertThrows(SdkAmbiguousOutcomeException.class, () -> service.mint("1000000", KEY));
    }

    @Test
    void getOperationStatusHandles200ConfirmedAnd404NotFound() {
        server.expect(requestTo("http://sdk.local/api/operations/" + KEY))
                .andExpect(method(HttpMethod.GET))
                .andExpect(header("Authorization", "Bearer secret-sdk-key"))
                .andRespond(withSuccess("{\"status\":\"CONFIRMED\",\"transactionId\":\"0.0.123@1700.1\"}",
                        MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://sdk.local/api/operations/missing-key"))
                .andRespond(withStatus(HttpStatus.NOT_FOUND));

        SdkOperationStatus ok = service.getOperationStatus(KEY);
        assertTrue(ok.known());
        assertTrue(ok.isConfirmed());
        assertEquals("0.0.123@1700.1", ok.transactionId());

        SdkOperationStatus missing = service.getOperationStatus("missing-key");
        assertTrue(missing.notFound());
        assertFalse(missing.known());
        server.verify();
    }

    @Test
    void methodRejectsBlankKeyRatherThanGeneratingOne() {
        assertThrows(IllegalArgumentException.class, () -> service.mint("1000000", " "));
        assertThrows(IllegalArgumentException.class, () -> service.mint("1000000", null));
    }


    @Test
    void statusLookupDoesNotInferConfirmationWhenStatusMissingOrIdGeneric() {
        server.expect(requestTo("http://sdk.local/api/operations/status-less"))
                .andRespond(withSuccess("{\"transactionId\":\"0.0.5@1700000000.000000001\"}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://sdk.local/api/operations/generic-id"))
                .andRespond(withSuccess("{\"id\":\"op-uuid\",\"message\":\"accepted\"}", MediaType.APPLICATION_JSON));

        assertFalse(service.getOperationStatus("status-less").isConfirmed());
        assertFalse(service.getOperationStatus("generic-id").isConfirmed());
        server.verify();
    }

}
