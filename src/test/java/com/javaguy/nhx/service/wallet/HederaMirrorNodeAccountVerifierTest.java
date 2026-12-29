package com.javaguy.nhx.service.wallet;

import com.google.protobuf.ByteString;
import com.hedera.hashgraph.sdk.PrivateKey;
import com.hedera.hashgraph.sdk.PublicKey;
import com.hedera.hashgraph.sdk.proto.Key;
import com.javaguy.nhx.exception.custom.ServiceUnavailableException;
import com.javaguy.nhx.config.properties.WalletProperties;
import com.javaguy.nhx.exception.custom.WalletMismatchException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

class HederaMirrorNodeAccountVerifierTest {
    private static final String BASE_URL = "https://mirror.example.test";

    private MockRestServiceServer server;
    private HederaMirrorNodeAccountVerifier verifier;

    @BeforeEach
    void setUp() {
        RestClient.Builder builder = RestClient.builder().baseUrl(BASE_URL);
        server = MockRestServiceServer.bindTo(builder).build();
        verifier = new HederaMirrorNodeAccountVerifier(builder.build());
    }

    @Test
    void verifiesMatchingEd25519MirrorKeyObject() {
        PublicKey publicKey = PrivateKey.generateED25519().getPublicKey();
        String protobufHex = hex(Key.newBuilder()
                .setEd25519(ByteString.copyFrom(publicKey.toBytesRaw())).build().toByteArray());

        expectAccount("{\"account\":\"0.0.12345\",\"key\":{\"_type\":\"ED25519\",\"key\":\"" + protobufHex + "\"}}");

        assertDoesNotThrow(() -> verifier.verifyAccountKey("hedera-testnet", "0.0.12345", publicKey));
        server.verify();
    }

    @Test
    void verifiesMatchingEcdsaMirrorKeyObjectAndRawKeyFallback() {
        PublicKey ecPublicKey = PrivateKey.generateECDSA().getPublicKey();
        String protobufHex = hex(Key.newBuilder()
                .setECDSASecp256K1(ByteString.copyFrom(ecPublicKey.toBytesRaw())).build().toByteArray());
        expectAccount("{\"key\":{\"_type\":\"ECDSA\",\"key\":\"" + protobufHex + "\"}}");
        assertDoesNotThrow(() -> verifier.verifyAccountKey("hedera-mainnet", "0.0.12345", ecPublicKey));
        server.verify();

        RestClient.Builder rawBuilder = RestClient.builder().baseUrl(BASE_URL);
        MockRestServiceServer rawServer = MockRestServiceServer.bindTo(rawBuilder).build();
        HederaMirrorNodeAccountVerifier rawVerifier = new HederaMirrorNodeAccountVerifier(rawBuilder.build());
        PublicKey edKey = PrivateKey.generateED25519().getPublicKey();
        rawServer.expect(requestTo(BASE_URL + "/api/v1/accounts/0.0.12345"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.OK).contentType(MediaType.APPLICATION_JSON)
                        .body("{\"key\":\"" + hex(edKey.toBytesRaw()) + "\"}"));

        assertDoesNotThrow(() -> rawVerifier.verifyAccountKey("hedera-testnet", "0.0.12345", edKey));
        rawServer.verify();
    }

    @Test
    void rejectsMismatchedKeyAndMismatchedCurve() {
        PublicKey accountKey = PrivateKey.generateED25519().getPublicKey();
        PublicKey attackerKey = PrivateKey.generateED25519().getPublicKey();
        String protobufHex = hex(Key.newBuilder()
                .setEd25519(ByteString.copyFrom(accountKey.toBytesRaw())).build().toByteArray());

        expectAccount("{\"key\":{\"_type\":\"ED25519\",\"key\":\"" + protobufHex + "\"}}");
        expectAccount("{\"key\":{\"_type\":\"ED25519\",\"key\":\"" + protobufHex + "\"}}");

        WalletMismatchException mismatch = assertThrows(WalletMismatchException.class,
                () -> verifier.verifyAccountKey("hedera-testnet", "0.0.12345", attackerKey));
        assertEquals(403, mismatch.getStatus().value());
        assertThrows(WalletMismatchException.class,
                () -> verifier.verifyAccountKey("hedera-testnet", "0.0.12345",
                        PrivateKey.generateECDSA().getPublicKey()));
        server.verify();
    }

    @Test
    void rejectsMissingAccount404AsWalletMismatch() {
        expectAccountStatus(HttpStatus.NOT_FOUND, "{\"_status\":{\"messages\":[{\"message\":\"Not found\"}]}}");
        assertThrows(WalletMismatchException.class,
                () -> verifier.verifyAccountKey("hedera-testnet", "0.0.12345", PrivateKey.generateED25519().getPublicKey()));
        server.verify();
    }

    @Test
    void rejectsMirror500And429AndMalformedResponsesAsServiceUnavailable() {
        PublicKey key = PrivateKey.generateED25519().getPublicKey();
        expectAccountStatus(HttpStatus.INTERNAL_SERVER_ERROR, "boom");
        expectAccountStatus(HttpStatus.TOO_MANY_REQUESTS, "rate limited");
        expectAccount("{\"account\":\"0.0.12345\"}");
        expectAccount("{\"key\":{\"_type\":\"ED25519\",\"key\":\"not-hex\"}}");

        assertThrows(ServiceUnavailableException.class,
                () -> verifier.verifyAccountKey("hedera-testnet", "0.0.12345", key));
        assertThrows(ServiceUnavailableException.class,
                () -> verifier.verifyAccountKey("hedera-testnet", "0.0.12345", key));
        assertThrows(ServiceUnavailableException.class,
                () -> verifier.verifyAccountKey("hedera-testnet", "0.0.12345", key));
        assertThrows(ServiceUnavailableException.class,
                () -> verifier.verifyAccountKey("hedera-testnet", "0.0.12345", key));
        server.verify();
    }

    @Test
    void springContextInstantiatesComponentViaWalletPropertiesConstructor() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(WalletProperties.class,
                    () -> new WalletProperties(null, "https://mirror.example.test", 10, "hedera-testnet"));
            context.register(HederaMirrorNodeAccountVerifier.class);
            context.refresh();
            assertEquals(HederaMirrorNodeAccountVerifier.class,
                    context.getBean(OnChainAccountVerifier.class).getClass());
        }
    }

    @Test
    void rejectsUnsupportedAccountKeyTypesWithoutTreatingThemAsVerified() {
        PublicKey key = PrivateKey.generateED25519().getPublicKey();
        String protobufHex = hex(Key.newBuilder()
                .setEd25519(ByteString.copyFrom(key.toBytesRaw())).build().toByteArray());
        expectAccount("{\"key\":{\"_type\":\"KeyList\",\"key\":\"" + protobufHex + "\"}}");

        assertThrows(WalletMismatchException.class,
                () -> verifier.verifyAccountKey("hedera-testnet", "0.0.12345", key));
        server.verify();
    }

    @Test
    void rejectsNetworkMismatchBeforeCallingMirror() {
        PublicKey key = PrivateKey.generateED25519().getPublicKey();
        HederaMirrorNodeAccountVerifier mainnetVerifier = new HederaMirrorNodeAccountVerifier(
                new com.javaguy.nhx.config.properties.WalletProperties(
                        java.time.Duration.ofMinutes(5),
                        "https://mainnet-public.mirrornode.hedera.com",
                        10));

        assertThrows(WalletMismatchException.class,
                () -> mainnetVerifier.verifyAccountKey("hedera-testnet", "0.0.12345", key));
    }

    private void expectAccount(String json) {
        expectAccountStatus(HttpStatus.OK, json);
    }

    private void expectAccountStatus(HttpStatus status, String body) {
        server.expect(requestTo(BASE_URL + "/api/v1/accounts/0.0.12345"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(status).contentType(MediaType.APPLICATION_JSON).body(body));
    }

    private String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    @Test
    void customProxyUrlWithoutConfiguredMirrorNetworkFailsFastAtStartup() {
        assertThrows(IllegalArgumentException.class, () -> new HederaMirrorNodeAccountVerifier(
                new com.javaguy.nhx.config.properties.WalletProperties(null, "https://mirror.internal.example", 10, null)));
    }
}
