package com.javaguy.nhx.service.wallet;

import com.google.protobuf.InvalidProtocolBufferException;
import com.hedera.hashgraph.sdk.PublicKey;
import com.hedera.hashgraph.sdk.proto.Key;
import com.javaguy.nhx.config.properties.WalletProperties;
import com.javaguy.nhx.exception.custom.ServiceUnavailableException;
import com.javaguy.nhx.exception.custom.WalletMismatchException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

import java.net.http.HttpClient;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Locale;

@Component
public class HederaMirrorNodeAccountVerifier implements OnChainAccountVerifier {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);

    private final RestClient restClient;
    private final String mirrorNetwork;

    @Autowired
    public HederaMirrorNodeAccountVerifier(WalletProperties properties) {
        this(buildClient(properties.mirrorNodeUrl()), resolveMirrorNetwork(properties));
    }

    private static String resolveMirrorNetwork(WalletProperties properties) {
        String configured = properties.mirrorNetwork();
        String resolved = (configured != null && !configured.isBlank())
                ? WalletAddressNormalizer.normalizeNetwork(configured)
                : networkForUrl(properties.mirrorNodeUrl());
        if (resolved == null) {
            throw new IllegalArgumentException("app.wallet.mirror-network is required when mirror-node-url has no mainnet/testnet name");
        }
        return resolved;
    }

    public HederaMirrorNodeAccountVerifier(RestClient restClient) {
        this(restClient, null);
    }

    private HederaMirrorNodeAccountVerifier(RestClient restClient, String mirrorNetwork) {
        this.restClient = restClient;
        this.mirrorNetwork = mirrorNetwork;
    }

    private static String networkForUrl(String url) {
        String lower = url.toLowerCase(Locale.ROOT);
        if (lower.contains("testnet")) return "hedera-testnet";
        if (lower.contains("mainnet")) return "hedera-mainnet";
        return null;
    }

    private static RestClient buildClient(String mirrorNodeUrl) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
        JdkClientHttpRequestFactory requestFactory = new JdkClientHttpRequestFactory(httpClient);
        requestFactory.setReadTimeout(READ_TIMEOUT);
        return RestClient.builder()
                .baseUrl(mirrorNodeUrl)
                .requestFactory(requestFactory)
                .build();
    }

    @Override
    public void verifyAccountKey(String network, String walletAddress, PublicKey publicKey) {
        if (mirrorNetwork != null && !mirrorNetwork.equals(network)) {
            throw new WalletMismatchException("Requested wallet network does not match configured Hedera mirror network");
        }
        JsonNode body;
        try {
            body = restClient.get()
                    .uri("/api/v1/accounts/{accountId}", walletAddress)
                    .accept(MediaType.APPLICATION_JSON)
                    .retrieve()
                    .body(JsonNode.class);
        } catch (HttpClientErrorException.NotFound e) {
            throw new WalletMismatchException("Hedera account not found on network");
        } catch (HttpStatusCodeException e) {
            if (e.getStatusCode().is5xxServerError() || e.getStatusCode().value() == 429) {
                throw new ServiceUnavailableException("Hedera mirror node is unavailable", e);
            }
            throw new WalletMismatchException("Hedera account could not be verified on network");
        } catch (ResourceAccessException e) {
            throw new ServiceUnavailableException("Hedera mirror node is unreachable", e);
        } catch (RestClientException e) {
            throw new ServiceUnavailableException("Hedera mirror node verification failed", e);
        }

        PublicKey onChainKey = extractPublicKey(body, walletAddress);
        if (onChainKey.isED25519() != publicKey.isED25519()) {
            throw new WalletMismatchException("Public key curve does not match the Hedera account key");
        }
        if (!MessageDigest.isEqual(onChainKey.toBytesRaw(), publicKey.toBytesRaw())) {
            throw new WalletMismatchException("Public key does not control the claimed Hedera account");
        }
    }

    private PublicKey extractPublicKey(JsonNode body, String walletAddress) {
        if (body == null || !body.isObject()) {
            throw new ServiceUnavailableException("Malformed response from Hedera mirror node");
        }
        JsonNode accountNode = body.get("account");
        if (accountNode != null && accountNode.isTextual() && !accountNode.asText().isBlank()) {
            final String returnedAccount;
            try {
                returnedAccount = WalletAddressNormalizer.normalizeAddress(accountNode.asText());
            } catch (RuntimeException e) {
                throw new WalletMismatchException("Mirror node account identifier is invalid");
            }
            if (!returnedAccount.equals(walletAddress)) {
                throw new WalletMismatchException("Mirror node account response does not match requested account");
            }
        }
        JsonNode keyNode = body.get("key");
        if (keyNode == null || keyNode.isNull()) {
            throw new ServiceUnavailableException("Mirror node account response has no public key");
        }

        String keyHex;
        String declaredType = null;
        if (keyNode.isObject()) {
            JsonNode typeNode = keyNode.get("_type");
            JsonNode valueNode = keyNode.get("key");
            if (typeNode != null && typeNode.isTextual()) {
                declaredType = typeNode.asString().trim().toUpperCase(Locale.ROOT);
            }
            if (valueNode == null || !valueNode.isTextual()) {
                throw new ServiceUnavailableException("Malformed public key object from Hedera mirror node");
            }
            keyHex = valueNode.asString().trim();
        } else if (keyNode.isTextual()) {
            keyHex = keyNode.asString().trim();
        } else {
            throw new ServiceUnavailableException("Malformed public key field from Hedera mirror node");
        }

        if (declaredType != null && !declaredType.equals("ED25519") && !declaredType.equals("ECDSA")) {
            throw new WalletMismatchException("Hedera account uses a key structure that cannot be verified as a single wallet key");
        }
        if (keyHex.startsWith("0x") || keyHex.startsWith("0X")) {
            keyHex = keyHex.substring(2);
        }

        final byte[] encoded;
        try {
            if (keyHex.isEmpty() || keyHex.length() % 2 != 0 || !keyHex.matches("(?i)^[0-9a-f]+$")) {
                throw new IllegalArgumentException("Invalid hex");
            }
            encoded = HexFormat.of().parseHex(keyHex);
        } catch (IllegalArgumentException e) {
            throw new ServiceUnavailableException("Mirror node returned an invalid public key encoding", e);
        }

        PublicKey parsed = parseKey(encoded, keyHex);
        if (declaredType != null) {
            boolean typeMatches = declaredType.equals("ED25519") ? parsed.isED25519() : parsed.isECDSA();
            if (!typeMatches) {
                throw new WalletMismatchException("Mirror node key type does not match its key bytes");
            }
        }
        return parsed;
    }

    private PublicKey parseKey(byte[] encoded, String keyHex) {
        try {
            Key protobufKey = Key.parseFrom(encoded);
            if (protobufKey.hasEd25519() && protobufKey.getEd25519().size() == 32) {
                return PublicKey.fromBytesED25519(protobufKey.getEd25519().toByteArray());
            }
            if (protobufKey.hasECDSASecp256K1() && protobufKey.getECDSASecp256K1().size() > 0) {
                return PublicKey.fromBytesECDSA(protobufKey.getECDSASecp256K1().toByteArray());
            }
        } catch (InvalidProtocolBufferException | IllegalArgumentException ignored) {
            // Fall through to raw or DER key formats below.
        }

        try {
            if (encoded.length == 32) {
                return PublicKey.fromBytesED25519(encoded);
            }
            if (encoded.length == 33) {
                return PublicKey.fromBytesECDSA(encoded);
            }
            return PublicKey.fromString(keyHex);
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("Unable to decode Hedera account public key", e);
        }
    }
}
