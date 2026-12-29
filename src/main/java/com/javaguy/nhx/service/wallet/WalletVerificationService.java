package com.javaguy.nhx.service.wallet;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.hedera.hashgraph.sdk.PublicKey;
import com.javaguy.nhx.config.properties.AppProperties;
import com.javaguy.nhx.config.properties.WalletProperties;
import com.javaguy.nhx.exception.custom.AccountDisabledException;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ForbiddenException;
import com.javaguy.nhx.exception.custom.KycNotVerifiedException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.TooManyRequestsException;
import com.javaguy.nhx.exception.custom.WalletAlreadyWhitelistedException;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

@Service
public class WalletVerificationService {
    private static final Logger log = LoggerFactory.getLogger(WalletVerificationService.class);
    private static final int MAX_FAILED_SIGNATURE_ATTEMPTS = 10;

    private final UserRepository userRepository;
    private final WalletRepository walletRepository;
    private final WalletChallengeRepository challengeRepository;
    private final WalletProperties walletProperties;
    private final AppProperties appProperties;
    private final OnChainAccountVerifier onChainAccountVerifier;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Cache<UUID, AtomicInteger> failedAttempts;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public WalletVerificationService(UserRepository userRepository,
                                     WalletRepository walletRepository,
                                     WalletChallengeRepository challengeRepository,
                                     WalletProperties walletProperties,
                                     AppProperties appProperties,
                                     OnChainAccountVerifier onChainAccountVerifier,
                                     Clock clock,
                                     PlatformTransactionManager transactionManager) {
        this.userRepository = userRepository;
        this.walletRepository = walletRepository;
        this.challengeRepository = challengeRepository;
        this.walletProperties = walletProperties;
        this.appProperties = appProperties;
        this.onChainAccountVerifier = onChainAccountVerifier;
        this.clock = clock;
        Duration attemptTtl = walletProperties.challengeTtl().multipliedBy(2);
        this.failedAttempts = Caffeine.newBuilder()
                .expireAfterWrite(attemptTtl)
                .maximumSize(100_000)
                .build();
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Transactional
    public WalletChallengeResponse createChallenge(UUID userId, WalletRequest request) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        if (!user.isEnabled()) {
            throw new AccountDisabledException("Account is disabled");
        }
        if (user.getKycStatus() != KycStatus.VERIFIED) {
            throw new KycNotVerifiedException("User KYC must be verified to link a wallet");
        }

        String network = WalletAddressNormalizer.normalizeNetwork(request.network());
        String walletAddress = WalletAddressNormalizer.normalizeAddress(request.walletAddress());

        walletRepository.findByWalletAddressAndNetwork(walletAddress, network).ifPresent(existing -> {
            if (existing.getUser() == null || !userId.equals(existing.getUser().getId())) {
                throw new WalletAlreadyWhitelistedException("Wallet is already registered");
            }
        });

        Instant now = Instant.now(clock);
        long recentChallenges = challengeRepository.countByUserIdAndCreatedAtAfter(
                userId, now.minus(Duration.ofHours(1)));
        if (recentChallenges >= walletProperties.maxChallengesPerHour()) {
            throw new TooManyRequestsException("Too many wallet verification challenges requested");
        }

        byte[] nonceBytes = new byte[24];
        secureRandom.nextBytes(nonceBytes);
        String nonce = Base64.getUrlEncoder().withoutPadding().encodeToString(nonceBytes);

        Instant issuedAt = now.truncatedTo(ChronoUnit.SECONDS);
        Instant expiresAt = issuedAt.plus(walletProperties.challengeTtl()).truncatedTo(ChronoUnit.SECONDS);
        String message = String.join("\n",
                "NHX KESY Wallet Ownership Verification",
                "Domain: " + appProperties.domain(),
                "Network: " + network,
                "Wallet: " + walletAddress,
                "User: " + userId,
                "Nonce: " + nonce,
                "Issued-At: " + issuedAt,
                "Expires-At: " + expiresAt,
                "I confirm I control this Hedera account and authorize it as my KESY payout wallet.");

        WalletChallenge challenge = WalletChallenge.builder()
                .user(user)
                .walletAddress(walletAddress)
                .network(network)
                .nonce(nonce)
                .message(message)
                .expiresAt(expiresAt)
                .createdAt(issuedAt)
                .build();
        WalletChallenge saved = challengeRepository.save(challenge);
        if (saved == null) {
            saved = challenge;
        }
        log.info("Wallet challenge created challengeId={} userId={}", saved.getId(), userId);

        return new WalletChallengeResponse(
                saved.getId(),
                saved.getWalletAddress(),
                saved.getNetwork(),
                saved.getMessage(),
                saved.getExpiresAt());
    }

    public WalletVerificationResponse verifyChallenge(UUID userId, VerifyWalletRequest request) {
        WalletChallenge initial = challengeRepository.findById(request.challengeId())
                .orElseThrow(() -> new ResourceNotFoundException("Wallet challenge not found"));
        validateChallengeState(userId, initial, Instant.now(clock));

        User userPreCheck = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        checkUserEligible(userPreCheck);

        AtomicInteger attemptCounter = failedAttempts.get(request.challengeId(), key -> new AtomicInteger(0));
        if (attemptCounter.get() >= MAX_FAILED_SIGNATURE_ATTEMPTS) {
            throw new TooManyRequestsException("Too many failed wallet verification attempts");
        }

        PublicKey publicKey;
        try {
            publicKey = PublicKey.fromString(request.publicKey().trim());
        } catch (RuntimeException e) {
            throw new BadRequestException("Invalid public key", e);
        }
        if (!publicKey.isED25519() && !publicKey.isECDSA()) {
            throw new BadRequestException("Unsupported public key type");
        }
        String keyType = publicKey.isED25519() ? "ED25519" : "ECDSA";

        byte[] decodedSignature = WalletSignatureCodec.decode(request.signature());
        byte[] signatureBytes = publicKey.isECDSA()
                ? WalletSignatureCodec.normalizeEcdsa(decodedSignature)
                : decodedSignature;

        byte[] messageBytes = initial.getMessage().getBytes(StandardCharsets.UTF_8);
        boolean signatureValid;
        try {
            signatureValid = publicKey.verify(messageBytes, signatureBytes);
        } catch (RuntimeException e) {
            signatureValid = false;
        }
        if (!signatureValid) {
            int failures = attemptCounter.incrementAndGet();
            log.warn("Wallet signature rejected challengeId={} userId={} failureCount={}",
                    initial.getId(), userId, failures);
            throw new ForbiddenException("Invalid wallet signature");
        }

        onChainAccountVerifier.verifyAccountKey(initial.getNetwork(), initial.getWalletAddress(), publicKey);

        WalletVerificationResponse response = transactionTemplate.execute(status ->
                completeActivation(userId, request.challengeId(), publicKey, keyType));
        if (response == null) {
            throw new IllegalStateException("Wallet verification returned no result");
        }
        failedAttempts.invalidate(request.challengeId());
        return response;
    }

    private WalletVerificationResponse completeActivation(UUID userId, UUID challengeId,
                                                           PublicKey publicKey, String keyType) {
        WalletChallenge challenge = challengeRepository.findByIdForUpdate(challengeId)
                .orElseThrow(() -> new ResourceNotFoundException("Wallet challenge not found"));
        Instant now = Instant.now(clock);
        validateChallengeState(userId, challenge, now);

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        checkUserEligible(user);

        Wallet wallet = walletRepository.findByWalletAddressAndNetwork(
                        challenge.getWalletAddress(), challenge.getNetwork())
                .orElseGet(() -> Wallet.builder()
                        .user(user)
                        .walletAddress(challenge.getWalletAddress())
                        .network(challenge.getNetwork())
                        .createdAt(now)
                        .build());

        if (wallet.getUser() != null && !userId.equals(wallet.getUser().getId())) {
            throw new WalletAlreadyWhitelistedException("Wallet is already registered");
        }

        wallet.setUser(user);
        wallet.setWalletAddress(challenge.getWalletAddress());
        wallet.setNetwork(challenge.getNetwork());
        wallet.setPublicKey(publicKey.toStringDER());
        wallet.setKeyType(keyType);
        wallet.setStatus(WalletStatus.ACTIVE);
        wallet.setVerifiedAt(now);
        Wallet savedWallet = walletRepository.save(wallet);
        if (savedWallet == null) {
            savedWallet = wallet;
        }

        challenge.setConsumedAt(now);
        challengeRepository.save(challenge);
        log.info("Wallet ownership verified walletId={} challengeId={} userId={}",
                savedWallet.getId(), challenge.getId(), userId);

        return new WalletVerificationResponse(
                savedWallet.getId(),
                savedWallet.getWalletAddress(),
                savedWallet.getNetwork(),
                savedWallet.getStatus(),
                savedWallet.getVerifiedAt(),
                savedWallet.isVerified());
    }

    private void validateChallengeState(UUID userId, WalletChallenge challenge, Instant now) {
        if (challenge.getUser() == null || !userId.equals(challenge.getUser().getId())) {
            throw new ForbiddenException("Challenge does not belong to this user");
        }
        if (challenge.getConsumedAt() != null) {
            throw new ConflictException("Challenge already used");
        }
        if (!challenge.getExpiresAt().isAfter(now)) {
            throw new BadRequestException("Challenge expired");
        }
    }

    private void checkUserEligible(User user) {
        if (!user.isEnabled()) {
            throw new AccountDisabledException("Account is disabled");
        }
        if (user.getKycStatus() != KycStatus.VERIFIED) {
            throw new KycNotVerifiedException("User KYC must be verified to link a wallet");
        }
    }
}
