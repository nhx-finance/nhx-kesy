package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.properties.MintProperties;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.KycNotVerifiedException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.model.dto.request.MintRequest;
import com.javaguy.nhx.model.dto.response.MintResponse;
import com.javaguy.nhx.model.dto.response.MintResponseDto;
import com.javaguy.nhx.model.dto.response.MintStatusResponse;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.repository.MintRepository;
import com.javaguy.nhx.repository.UserRepository;
import com.javaguy.nhx.repository.WalletRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class MintRequestService {

    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("[A-Za-z0-9._:-]{1,128}");
    private static final int MAX_HISTORY_SIZE = 100;

    private final MintRepository mintRepository;
    private final UserRepository userRepository;
    private final WalletRepository walletRepository;
    private final NotificationOutboxService notificationOutboxService;
    private final MintStateMachine stateMachine;
    private final MintAuditService auditService;
    private final MintProperties mintProperties;
    private final Clock clock;

    @PersistenceContext
    private EntityManager entityManager;

    @Transactional
    public MintResponse requestMint(UUID userId, MintRequest request) {
        return doRequestMint(userId, request, null).response();
    }

    @Transactional
    public MintResponse requestMint(UUID userId, MintRequest request, String idempotencyKey) {
        return doRequestMint(userId, request, idempotencyKey).response();
    }

    @Transactional
    public MintSubmissionResult requestMintWithResult(UUID userId, MintRequest request, String idempotencyKey) {
        return doRequestMint(userId, request, idempotencyKey);
    }

    private MintSubmissionResult doRequestMint(UUID userId, MintRequest request, String rawIdempotencyKey) {
        String idempotencyKey = normalizeIdempotencyKey(rawIdempotencyKey);

        User user = entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
        if (user == null) {
            throw new ResourceNotFoundException("User not found");
        }
        if (!user.isEnabled() || user.getKycStatus() != KycStatus.VERIFIED) {
            throw new KycNotVerifiedException("Account must be enabled with KYC VERIFIED to initiate a mint request");
        }

        BigDecimal tokensAmount = MintConventions.validateAndScaleMintAmount(
                request.getAmountKes(), mintProperties.minimumAmountKes(), mintProperties.kesToTokenRate());

        Wallet wallet = walletRepository.findById(request.getWalletId())
                .orElseThrow(() -> new ResourceNotFoundException("Wallet not found"));
        MintConventions.verifyWallet(wallet, userId, mintProperties.network());

        BigDecimal amountKes = request.getAmountKes().setScale(2, java.math.RoundingMode.UNNECESSARY);
        String requestHash = MintConventions.sha256Hex(amountKes.toPlainString() + "|" + request.getWalletId());

        if (idempotencyKey != null) {
            var existing = mintRepository.findByUserIdAndClientIdempotencyKey(userId, idempotencyKey);
            if (existing.isPresent()) {
                Mint prior = existing.get();
                if (requestHash.equals(prior.getClientRequestHash())) {
                    return new MintSubmissionResult(toMintResponse(prior), false);
                }
                throw new ConflictException("Idempotency key already used with a different payload");
            }
        }

        Instant now = Instant.now(clock);
        String paymentReference = "KESY-" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 16).toUpperCase(Locale.ROOT);

        Mint mint = Mint.builder()
                .user(user)
                .wallet(wallet)
                .amountKes(amountKes)
                .tokensAmount(tokensAmount)
                .status(MintStatus.REQUESTED)
                .dateInitiated(LocalDate.now(clock))
                .paymentReference(paymentReference)
                .paymentExpiresAt(now.plus(mintProperties.paymentWindow()))
                .clientIdempotencyKey(idempotencyKey)
                .clientRequestHash(requestHash)
                .build();

        Mint saved = mintRepository.save(mint);

        auditService.record(saved, null, MintStatus.REQUESTED, "CREATED",
                userId, "USER", null, null, Map.of("paymentReference", paymentReference));
        stateMachine.transition(saved, MintStatus.PAYMENT_PENDING);
        auditService.record(saved, MintStatus.REQUESTED, "PAYMENT_WINDOW_STARTED",
                userId, "USER", null, null,
                Map.of("paymentReference", paymentReference, "paymentExpiresAt", saved.getPaymentExpiresAt().toString()));

        notificationOutboxService.enqueueForUser(user, OutboxEventType.MINT_STATUS_CHANGED,
                MintConventions.mintNotificationVars(saved, MintStatus.PAYMENT_PENDING.name(), null,
                        "Payment pending. Use payment reference " + paymentReference),
                "mint-created:" + saved.getId());

        return new MintSubmissionResult(toMintResponse(saved), true);
    }

    private static String normalizeIdempotencyKey(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || !IDEMPOTENCY_KEY_PATTERN.matcher(trimmed).matches()) {
            throw new BadRequestException("Idempotency-Key must be 1-128 characters of [A-Za-z0-9._:-]");
        }
        return trimmed;
    }

    private MintResponse toMintResponse(Mint mint) {
        return MintResponse.builder()
                .requestId(mint.getId())
                .status(mint.getStatus())
                .amountKes(mint.getAmountKes())
                .paymentReference(mint.getPaymentReference())
                .paymentExpiresAt(mint.getPaymentExpiresAt())
                .transactionId(null)
                .build();
    }

    @Transactional(readOnly = true)
    public MintStatusResponse getMintStatus(UUID userId, UUID requestId) {
        Mint mint = mintRepository.findByUserIdAndId(userId, requestId)
                .orElseThrow(() -> new ResourceNotFoundException("Mint request not found for this user"));

        BigDecimal tokensMinted = mint.getTokensMinted() != null ? mint.getTokensMinted() : BigDecimal.ZERO;
        return MintStatusResponse.builder()
                .requestId(mint.getId())
                .status(mint.getStatus())
                .tokensMinted(tokensMinted)
                .dateInitiated(mint.getCreatedAt())
                .dateCompleted(mint.getCompletedAt())
                .paymentReference(mint.getPaymentReference())
                .paymentExpiresAt(mint.getPaymentExpiresAt())
                .version(mint.getVersion())
                .build();
    }

    @Transactional(readOnly = true)
    public List<MintResponseDto> getAllMintsForUser(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found with ID: " + userId));
        return mintRepository.findByUser(user,
                        PageRequest.of(0, MAX_HISTORY_SIZE, Sort.by(Sort.Order.desc("createdAt"))))
                .stream()
                .map(this::convertToDto)
                .toList();
    }

    private MintResponseDto convertToDto(Mint mint) {
        return MintResponseDto.builder()
                .id(mint.getId())
                .amountKes(mint.getAmountKes())
                .status(mint.getStatus())
                .dateInitiated(mint.getDateInitiated())
                .treasuryTransactionId(mint.getTreasuryTransactionId())
                .createdAt(mint.getCreatedAt())
                .walletAddress(mint.getWallet().getWalletAddress())
                .build();
    }
}
