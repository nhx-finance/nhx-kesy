package com.javaguy.nhx.service.wallet;

import com.hedera.hashgraph.sdk.PrivateKey;
import com.hedera.hashgraph.sdk.PublicKey;
import com.javaguy.nhx.config.properties.AppProperties;
import com.javaguy.nhx.config.properties.WalletProperties;
import com.javaguy.nhx.exception.custom.AccountDisabledException;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ForbiddenException;
import com.javaguy.nhx.exception.custom.KycNotVerifiedException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.ServiceUnavailableException;
import com.javaguy.nhx.exception.custom.TooManyRequestsException;
import com.javaguy.nhx.exception.custom.WalletAlreadyWhitelistedException;
import com.javaguy.nhx.exception.custom.WalletMismatchException;
import com.javaguy.nhx.model.dto.request.VerifyWalletRequest;
import com.javaguy.nhx.model.dto.request.WalletRequest;
import com.javaguy.nhx.model.dto.response.WalletChallengeResponse;
import com.javaguy.nhx.model.dto.response.WalletVerificationResponse;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.model.entity.WalletChallenge;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.model.enums.WalletStatus;
import com.javaguy.nhx.repository.UserRepository;
import com.javaguy.nhx.repository.WalletChallengeRepository;
import com.javaguy.nhx.repository.WalletRepository;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERSequence;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.jpa.repository.Lock;

import jakarta.persistence.LockModeType;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class WalletVerificationServiceTest {

    @Mock
    private UserRepository userRepository;
    @Mock
    private WalletRepository walletRepository;
    @Mock
    private WalletChallengeRepository challengeRepository;
    @Mock
    private OnChainAccountVerifier onChainAccountVerifier;

    private AdjustableClock clock;
    private WalletVerificationService service;
    private UUID userId;
    private User user;

    @BeforeEach
    void setUp() {
        clock = new AdjustableClock(Instant.parse("2026-02-03T04:05:06.987654Z"));
        WalletProperties walletProperties = new WalletProperties(Duration.ofMinutes(5), "http://localhost:1", 3);
        AppProperties appProperties = new AppProperties(null, null, null, null, "kesy.nhx.test");
        org.springframework.transaction.PlatformTransactionManager txManager =
                org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
        org.mockito.Mockito.lenient().when(txManager.getTransaction(any())).thenAnswer(inv ->
                new org.springframework.transaction.support.SimpleTransactionStatus());
        service = new WalletVerificationService(userRepository, walletRepository, challengeRepository,
                walletProperties, appProperties, onChainAccountVerifier, clock, txManager);

        userId = UUID.randomUUID();
        user = User.builder()
                .id(userId)
                .email("holder@example.test")
                .enabled(true)
                .kycStatus(KycStatus.VERIFIED)
                .build();

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(walletRepository.findByWalletAddressAndNetwork(any(), any())).thenReturn(Optional.empty());
        when(challengeRepository.countByUserIdAndCreatedAtAfter(any(), any())).thenReturn(0L);
        when(challengeRepository.save(any(WalletChallenge.class))).thenAnswer(invocation -> {
            WalletChallenge c = invocation.getArgument(0);
            if (c.getId() == null) {
                c.setId(UUID.randomUUID());
            }
            return c;
        });
        when(walletRepository.save(any(Wallet.class))).thenAnswer(invocation -> {
            Wallet w = invocation.getArgument(0);
            if (w.getId() == null) {
                w.setId(UUID.randomUUID());
            }
            return w;
        });
    }

    @Test
    void createChallenge_BuildsExactCanonicalMessageAndNormalizesInput() {
        WalletRequest request = new WalletRequest("  0.0.12345  ", "TestNet");
        WalletChallengeResponse response = service.createChallenge(userId, request);

        assertNotNull(response.challengeId());
        assertEquals("0.0.12345", response.walletAddress());
        assertEquals("hedera-testnet", response.network());
        Instant expectedIssued = Instant.parse("2026-02-03T04:05:06Z");
        Instant expectedExpiry = Instant.parse("2026-02-03T04:10:06Z");
        assertEquals(expectedExpiry, response.expiresAt());

        String[] lines = response.message().split("\n", -1);
        assertEquals(9, lines.length);
        assertEquals("NHX KESY Wallet Ownership Verification", lines[0]);
        assertEquals("Domain: kesy.nhx.test", lines[1]);
        assertEquals("Network: hedera-testnet", lines[2]);
        assertEquals("Wallet: 0.0.12345", lines[3]);
        assertEquals("User: " + userId, lines[4]);
        assertTrue(lines[5].startsWith("Nonce: "));
        String nonce = lines[5].substring("Nonce: ".length());
        assertEquals(32, nonce.length());
        assertTrue(nonce.matches("[A-Za-z0-9_-]{32}"));
        assertEquals("Issued-At: " + DateTimeFormatter.ISO_INSTANT.format(expectedIssued), lines[6]);
        assertEquals("Expires-At: " + DateTimeFormatter.ISO_INSTANT.format(expectedExpiry), lines[7]);
        assertEquals("I confirm I control this Hedera account and authorize it as my KESY payout wallet.", lines[8]);

        ArgumentCaptor<WalletChallenge> captor = ArgumentCaptor.forClass(WalletChallenge.class);
        verify(challengeRepository).save(captor.capture());
        assertEquals(response.message(), captor.getValue().getMessage());
        assertEquals(expectedIssued, captor.getValue().getCreatedAt());
        assertEquals(expectedExpiry, captor.getValue().getExpiresAt());
    }

    @ParameterizedTest
    @CsvSource({
            "mainnet, hedera-mainnet",
            "MAINNET, hedera-mainnet",
            "hedera-mainnet, hedera-mainnet",
            "hedera-MAINNET, hedera-mainnet",
            "testnet, hedera-testnet",
            "TestNet, hedera-testnet",
            "hedera-testnet, hedera-testnet"
    })
    void createChallenge_NormalizesNetworkAliases(String input, String expected) {
        WalletChallengeResponse response = service.createChallenge(userId, new WalletRequest("0.0.77", input));
        assertEquals(expected, response.network());
    }

    @ParameterizedTest
    @ValueSource(strings = {"previewnet", "hedera-previewnet", "ethereum", "0.0.1", " "})
    void createChallenge_RejectsUnsupportedNetworks(String network) {
        assertThrows(BadRequestException.class,
                () -> service.createChallenge(userId, new WalletRequest("0.0.12345", network)));
        verify(challengeRepository, never()).save(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "0x123abc", "0.0.-1", "-1.0.1", "0.-1.5", "0.0.0", "0.0.12345-xyz", "1.2.abc", "1.2", "1.2.3.4", "0.0.123abc"
    })
    void createChallenge_RejectsNonCanonicalAccountIds(String address) {
        assertThrows(BadRequestException.class,
                () -> service.createChallenge(userId, new WalletRequest(address, "testnet")));
        verify(challengeRepository, never()).save(any());
    }

    @Test
    void createChallenge_RejectsMissingUserDisabledUserAndUnverifiedKyc() {
        when(userRepository.findById(userId)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class,
                () -> service.createChallenge(userId, new WalletRequest("0.0.1", "testnet")));

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        user.setEnabled(false);
        assertThrows(AccountDisabledException.class,
                () -> service.createChallenge(userId, new WalletRequest("0.0.1", "testnet")));

        user.setEnabled(true);
        user.setKycStatus(KycStatus.PENDING);
        assertThrows(KycNotVerifiedException.class,
                () -> service.createChallenge(userId, new WalletRequest("0.0.1", "testnet")));

        verify(challengeRepository, never()).save(any());
    }

    @Test
    void createChallenge_RejectsWalletBoundToAnotherUserButAllowsSameUserReVerification() {
        User otherUser = User.builder().id(UUID.randomUUID()).build();
        Wallet existing = Wallet.builder().user(otherUser).walletAddress("0.0.12345").network("hedera-testnet").build();
        when(walletRepository.findByWalletAddressAndNetwork("0.0.12345", "hedera-testnet"))
                .thenReturn(Optional.of(existing));

        assertThrows(WalletAlreadyWhitelistedException.class,
                () -> service.createChallenge(userId, new WalletRequest("0.0.12345", "testnet")));

        existing.setUser(user);
        assertNotNull(service.createChallenge(userId, new WalletRequest("0.0.12345", "testnet")));
    }

    @Test
    void createChallenge_EnforcesHourlyRateLimit() {
        when(challengeRepository.countByUserIdAndCreatedAtAfter(eq(userId), any())).thenReturn(3L);
        assertThrows(TooManyRequestsException.class,
                () -> service.createChallenge(userId, new WalletRequest("0.0.12345", "testnet")));
        verify(challengeRepository, never()).save(any());

        when(challengeRepository.countByUserIdAndCreatedAtAfter(eq(userId), any())).thenReturn(2L);
        assertNotNull(service.createChallenge(userId, new WalletRequest("0.0.12345", "testnet")));
    }

    @Test
    void verifyChallenge_Ed25519HexSignatureActivatesWalletAndConsumesChallenge() {
        PrivateKey privateKey = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(privateKey.getPublicKey(), user);
        String hexSig = HexFormat.of().formatHex(privateKey.sign(challenge.getMessage().getBytes(StandardCharsets.UTF_8)));

        WalletVerificationResponse response = service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), hexSig, privateKey.getPublicKey().toStringDER()));

        assertTrue(response.verified());
        assertEquals(WalletStatus.ACTIVE, response.status());
        assertEquals("0.0.12345", response.walletAddress());
        assertEquals("hedera-testnet", response.network());
        assertNotNull(response.verifiedAt());
        assertNotNull(challenge.getConsumedAt());

        ArgumentCaptor<Wallet> walletCaptor = ArgumentCaptor.forClass(Wallet.class);
        verify(walletRepository).save(walletCaptor.capture());
        Wallet saved = walletCaptor.getValue();
        assertEquals("ED25519", saved.getKeyType());
        assertEquals(privateKey.getPublicKey().toStringDER(), saved.getPublicKey());
        assertTrue(saved.isVerified());
        verify(onChainAccountVerifier).verifyAccountKey(eq("hedera-testnet"), eq("0.0.12345"),
                eq(privateKey.getPublicKey()));
        verify(challengeRepository).findByIdForUpdate(challenge.getId());
    }

    @Test
    void verifyChallenge_Ed25519Base64StandardAndUrlSafeSignaturesVerify() {
        PrivateKey privateKey = PrivateKey.generateED25519();
        WalletChallenge standardChallenge = persistedChallenge(privateKey.getPublicKey(), user);
        byte[] signature = privateKey.sign(standardChallenge.getMessage().getBytes(StandardCharsets.UTF_8));
        String stdB64 = Base64.getEncoder().encodeToString(signature);
        assertTrue(service.verifyChallenge(userId,
                new VerifyWalletRequest(standardChallenge.getId(), stdB64, privateKey.getPublicKey().toStringRaw())).verified());

        WalletChallenge urlChallenge = persistedChallenge(privateKey.getPublicKey(), user);
        byte[] urlBytes = privateKey.sign(urlChallenge.getMessage().getBytes(StandardCharsets.UTF_8));
        String urlB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(urlBytes);
        assertTrue(service.verifyChallenge(userId,
                new VerifyWalletRequest(urlChallenge.getId(), urlB64, privateKey.getPublicKey().toStringRaw())).verified());
        verify(walletRepository, times(2)).save(any(Wallet.class));
    }

    @Test
    void verifyChallenge_EcdsaRaw64SdkSignatureRoundTrips() {
        PrivateKey privateKey = PrivateKey.generateECDSA();
        WalletChallenge challenge = persistedChallenge(privateKey.getPublicKey(), user);
        byte[] message = challenge.getMessage().getBytes(StandardCharsets.UTF_8);
        byte[] signature = privateKey.sign(message);
        assertEquals(64, signature.length);
        assertTrue(privateKey.getPublicKey().verify(message, signature));

        WalletVerificationResponse response = service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(),
                        HexFormat.of().formatHex(signature), privateKey.getPublicKey().toStringDER()));
        assertTrue(response.verified());
        ArgumentCaptor<Wallet> captor = ArgumentCaptor.forClass(Wallet.class);
        verify(walletRepository).save(captor.capture());
        assertEquals("ECDSA", captor.getValue().getKeyType());
    }

    @Test
    void verifyChallenge_EcdsaDerSignatureIsNormalizedToRawAndAccepted() throws Exception {
        PrivateKey privateKey = PrivateKey.generateECDSA();
        WalletChallenge challenge = persistedChallenge(privateKey.getPublicKey(), user);
        byte[] message = challenge.getMessage().getBytes(StandardCharsets.UTF_8);
        byte[] raw = privateKey.sign(message);

        BigInteger r = new BigInteger(1, Arrays.copyOfRange(raw, 0, 32));
        BigInteger s = new BigInteger(1, Arrays.copyOfRange(raw, 32, 64));
        byte[] der = new DERSequence(new ASN1Integer[]{new ASN1Integer(r), new ASN1Integer(s)}).getEncoded();
        assertEquals(0x30, der[0] & 0xFF);
        assertTrue(der.length >= 70 && der.length <= 72);

        WalletVerificationResponse response = service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), HexFormat.of().formatHex(der),
                        privateKey.getPublicKey().toStringDER()));
        assertTrue(response.verified());
    }

    @Test
    void verifyChallenge_RejectsWrongPrivateKeyTamperedMessageAndWrongNonce() {
        PrivateKey ownerKey = PrivateKey.generateED25519();
        PrivateKey wrongKey = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(ownerKey.getPublicKey(), user);

        byte[] wrongKeySig = wrongKey.sign(challenge.getMessage().getBytes(StandardCharsets.UTF_8));
        assertThrows(ForbiddenException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(),
                        HexFormat.of().formatHex(wrongKeySig), ownerKey.getPublicKey().toStringDER())));

        byte[] messageWithDifferentNonce = (challenge.getMessage().substring(0, challenge.getMessage().indexOf("Nonce: "))
                + "Nonce: different-nonce\n" + challenge.getMessage().substring(challenge.getMessage().indexOf("Issued-At:")))
                .getBytes(StandardCharsets.UTF_8);
        byte[] nonceSig = ownerKey.sign(messageWithDifferentNonce);
        assertThrows(ForbiddenException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(),
                        HexFormat.of().formatHex(nonceSig), ownerKey.getPublicKey().toStringDER())));
        assertNull(challenge.getConsumedAt());
        verify(walletRepository, never()).save(any());
        verify(onChainAccountVerifier, never()).verifyAccountKey(any(), any(), any());
    }

    @Test
    void verifyChallenge_RejectsSignatureOverMessageOtherThanStoredDbMessage() {
        PrivateKey privateKey = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(privateKey.getPublicKey(), user);
        byte[] signature = privateKey.sign("some other message".getBytes(StandardCharsets.UTF_8));

        assertThrows(ForbiddenException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), HexFormat.of().formatHex(signature),
                        privateKey.getPublicKey().toStringDER())));
        assertNull(challenge.getConsumedAt());
        verify(walletRepository, never()).save(any());
    }

    @Test
    void verifyChallenge_SequentialReplayRejectedAfterFirstSuccessSavesWalletOnce() {
        PrivateKey privateKey = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(privateKey.getPublicKey(), user);
        String signature = HexFormat.of().formatHex(privateKey.sign(challenge.getMessage().getBytes(StandardCharsets.UTF_8)));
        VerifyWalletRequest request = new VerifyWalletRequest(challenge.getId(), signature,
                privateKey.getPublicKey().toStringDER());

        assertTrue(service.verifyChallenge(userId, request).verified());
        assertNotNull(challenge.getConsumedAt());

        ConflictException replay = assertThrows(ConflictException.class,
                () -> service.verifyChallenge(userId, request));
        assertEquals("Challenge already used", replay.getMessage());
        verify(walletRepository, times(1)).save(any(Wallet.class));
        verify(onChainAccountVerifier, times(1)).verifyAccountKey(any(), any(), any());
    }

    @Test
    void verifyChallenge_ExpiredAtExactBoundaryRejectedAndNotConsumed() {
        PrivateKey privateKey = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(privateKey.getPublicKey(), user);
        String signature = HexFormat.of().formatHex(privateKey.sign(challenge.getMessage().getBytes(StandardCharsets.UTF_8)));

        clock.setInstant(challenge.getExpiresAt()); // exact expiry instant is expired
        assertThrows(BadRequestException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), signature, privateKey.getPublicKey().toStringDER())));

        clock.advance(Duration.ofSeconds(1));
        assertThrows(BadRequestException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), signature, privateKey.getPublicKey().toStringDER())));
        assertNull(challenge.getConsumedAt());
        verify(walletRepository, never()).save(any());
    }

    @Test
    void verifyChallenge_RejectsMissingChallengeAndOtherUsersChallenge() {
        UUID challengeId = UUID.randomUUID();
        when(challengeRepository.findByIdForUpdate(challengeId)).thenReturn(Optional.empty());
        org.mockito.Mockito.lenient().when(challengeRepository.findById(challengeId)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challengeId, "aabb", "ccdd")));

        User otherUser = User.builder().id(UUID.randomUUID()).build();
        PrivateKey key = PrivateKey.generateED25519();
        WalletChallenge otherChallenge = persistedChallenge(key.getPublicKey(), otherUser);
        String sig = HexFormat.of().formatHex(key.sign(otherChallenge.getMessage().getBytes(StandardCharsets.UTF_8)));
        assertThrows(ForbiddenException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(otherChallenge.getId(), sig, key.getPublicKey().toStringDER())));
        assertNull(otherChallenge.getConsumedAt());
        verify(walletRepository, never()).save(any());
    }

    @Test
    void verifyChallenge_InvalidPublicKeyAndMalformedSignatureReturnBadRequest() {
        PrivateKey key = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(key.getPublicKey(), user);

        assertThrows(BadRequestException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), "aabb", "not-a-public-key")));
        assertThrows(BadRequestException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), "!!!not-base64!!!", key.getPublicKey().toStringDER())));
        assertThrows(BadRequestException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), "%%%invalid%%%", key.getPublicKey().toStringDER())));
    }

    @Test
    void verifyChallenge_MalformedDerEcdsaRejectedAsBadRequest() {
        PrivateKey key = PrivateKey.generateECDSA();
        WalletChallenge challenge = persistedChallenge(key.getPublicKey(), user);
        byte[] malformedDer = new byte[]{0x30, 0x46, 0x02, (byte) 0xFF, 0x01};
        assertThrows(BadRequestException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), HexFormat.of().formatHex(malformedDer), key.getPublicKey().toStringDER())));
        assertNull(challenge.getConsumedAt());
    }

    @Test
    void verifyChallenge_MirrorOutageOrChainKeyMismatchDoesNotActivateOrConsume() {
        PrivateKey key = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(key.getPublicKey(), user);
        String sig = HexFormat.of().formatHex(key.sign(challenge.getMessage().getBytes(StandardCharsets.UTF_8)));
        VerifyWalletRequest request = new VerifyWalletRequest(challenge.getId(), sig, key.getPublicKey().toStringDER());

        doThrow(new ServiceUnavailableException("Mirror down")).when(onChainAccountVerifier)
                .verifyAccountKey(any(), any(), any());
        assertThrows(ServiceUnavailableException.class, () -> service.verifyChallenge(userId, request));
        assertNull(challenge.getConsumedAt());

        doThrow(new WalletMismatchException("Public key does not control account")).when(onChainAccountVerifier)
                .verifyAccountKey(any(), any(), any());
        assertThrows(WalletMismatchException.class, () -> service.verifyChallenge(userId, request));
        assertNull(challenge.getConsumedAt());
        verify(walletRepository, never()).save(any());
    }

    @Test
    void verifyChallenge_DoesNotOverwriteWalletOwnedByAnotherUser() {
        PrivateKey key = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(key.getPublicKey(), user);
        String sig = HexFormat.of().formatHex(key.sign(challenge.getMessage().getBytes(StandardCharsets.UTF_8)));
        User otherUser = User.builder().id(UUID.randomUUID()).build();
        Wallet otherWallet = Wallet.builder().id(UUID.randomUUID()).user(otherUser)
                .walletAddress("0.0.12345").network("hedera-testnet").build();
        when(walletRepository.findByWalletAddressAndNetwork("0.0.12345", "hedera-testnet"))
                .thenReturn(Optional.of(otherWallet));

        assertThrows(WalletAlreadyWhitelistedException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), sig, key.getPublicKey().toStringDER())));
        verify(walletRepository, never()).save(any());
        assertNull(challenge.getConsumedAt());
    }

    @Test
    void verifyChallenge_UpdatesExistingPendingWalletForSameUser() {
        PrivateKey key = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(key.getPublicKey(), user);
        String sig = HexFormat.of().formatHex(key.sign(challenge.getMessage().getBytes(StandardCharsets.UTF_8)));
        UUID existingId = UUID.randomUUID();
        Wallet existing = Wallet.builder().id(existingId).user(user).walletAddress("0.0.12345")
                .network("hedera-testnet").status(WalletStatus.PENDING_VERIFICATION).build();
        when(walletRepository.findByWalletAddressAndNetwork("0.0.12345", "hedera-testnet"))
                .thenReturn(Optional.of(existing));

        WalletVerificationResponse response = service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), sig, key.getPublicKey().toStringDER()));
        assertEquals(existingId, response.walletId());
        assertTrue(response.verified());
        assertEquals(WalletStatus.ACTIVE, existing.getStatus());
    }

    @Test
    void verifyChallenge_FailedAttemptCapBlocksInfiniteOracleAttempts() {
        PrivateKey key = PrivateKey.generateED25519();
        WalletChallenge challenge = persistedChallenge(key.getPublicKey(), user);
        String badSig = HexFormat.of().formatHex(new byte[64]);

        for (int i = 0; i < 10; i++) {
            assertThrows(ForbiddenException.class, () -> service.verifyChallenge(userId,
                    new VerifyWalletRequest(challenge.getId(), badSig, key.getPublicKey().toStringDER())));
        }
        assertThrows(TooManyRequestsException.class, () -> service.verifyChallenge(userId,
                new VerifyWalletRequest(challenge.getId(), badSig, key.getPublicKey().toStringDER())));
        verify(onChainAccountVerifier, never()).verifyAccountKey(any(), any(), any());
    }

    @Test
    void repositoryUsesPessimisticWriteLockForChallengeLookup() throws Exception {
        Lock lock = WalletChallengeRepository.class
                .getMethod("findByIdForUpdate", UUID.class).getAnnotation(Lock.class);
        assertNotNull(lock);
        assertEquals(LockModeType.PESSIMISTIC_WRITE, lock.value());
    }

    private WalletChallenge persistedChallenge(PublicKey publicKey, User owner) {
        Instant issuedAt = clock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        Instant expiresAt = issuedAt.plus(Duration.ofMinutes(5));
        String message = String.join("\n",
                "NHX KESY Wallet Ownership Verification",
                "Domain: kesy.nhx.test",
                "Network: hedera-testnet",
                "Wallet: 0.0.12345",
                "User: " + owner.getId(),
                "Nonce: nonce123",
                "Issued-At: " + issuedAt,
                "Expires-At: " + expiresAt,
                "I confirm I control this Hedera account and authorize it as my KESY payout wallet.");
        WalletChallenge challenge = WalletChallenge.builder()
                .id(UUID.randomUUID())
                .user(owner)
                .walletAddress("0.0.12345")
                .network("hedera-testnet")
                .nonce("nonce123")
                .message(message)
                .createdAt(issuedAt)
                .expiresAt(expiresAt)
                .build();
        when(challengeRepository.findByIdForUpdate(challenge.getId())).thenReturn(Optional.of(challenge));
        org.mockito.Mockito.lenient().when(challengeRepository.findById(challenge.getId())).thenReturn(Optional.of(challenge));
        return challenge;
    }

    private static final class AdjustableClock extends Clock {
        private Instant instant;

        private AdjustableClock(Instant instant) {
            this.instant = instant;
        }

        void setInstant(Instant instant) {
            this.instant = instant;
        }

        void advance(Duration duration) {
            this.instant = this.instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
