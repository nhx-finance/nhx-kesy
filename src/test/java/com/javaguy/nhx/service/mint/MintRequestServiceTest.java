package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.properties.MintProperties;
import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.InvalidMintAmountException;
import com.javaguy.nhx.exception.custom.KycNotVerifiedException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.WalletMismatchException;
import com.javaguy.nhx.exception.custom.WalletNotVerifiedException;
import com.javaguy.nhx.model.dto.request.MintRequest;
import com.javaguy.nhx.model.dto.response.MintResponseDto;
import com.javaguy.nhx.model.dto.response.MintStatusResponse;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.model.enums.WalletStatus;
import com.javaguy.nhx.repository.MintRepository;
import com.javaguy.nhx.repository.UserRepository;
import com.javaguy.nhx.repository.WalletRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import com.javaguy.nhx.util.AppConstants;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MintRequestServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");

    @Mock private MintRepository mintRepository;
    @Mock private UserRepository userRepository;
    @Mock private WalletRepository walletRepository;
    @Mock private NotificationOutboxService notificationOutboxService;
    @Mock private MintAuditService auditService;
    @Mock private EntityManager entityManager;

    private MintRequestService service;
    private UUID userId;
    private UUID walletId;
    private User user;
    private Wallet wallet;
    private MintRequest request;
    private MintProperties properties;

    @BeforeEach
    void setUp() {
        userId = UUID.randomUUID();
        walletId = UUID.randomUUID();

        user = User.builder()
                .id(userId).email("alice@example.com").firstName("Alice")
                .kycStatus(KycStatus.VERIFIED).enabled(true)
                .createdAt(NOW).build();

        wallet = Wallet.builder()
                .id(walletId).user(user).walletAddress("0.0.12345")
                .network("hedera-testnet").status(WalletStatus.ACTIVE)
                .verifiedAt(NOW.minusSeconds(3600)).build();

        request = new MintRequest();
        request.setAmountKes(new BigDecimal("1000000.00"));
        request.setWalletId(walletId);

        properties = new MintProperties(
                new BigDecimal("1000000.00"), BigDecimal.ONE, "hedera-testnet",
                Duration.ofHours(24), Duration.ofMinutes(15), false, Duration.ofSeconds(30), "");

        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        service = new MintRequestService(mintRepository, userRepository, walletRepository,
                notificationOutboxService, new MintStateMachine(), auditService, properties, clock);
        ReflectionTestUtils.setField(service, "entityManager", entityManager);

        when(entityManager.find(eq(User.class), eq(userId), eq(LockModeType.PESSIMISTIC_WRITE)))
                .thenReturn(user);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(walletRepository.findById(walletId)).thenReturn(Optional.of(wallet));
        when(mintRepository.save(any(Mint.class))).thenAnswer(inv -> {
            Mint m = inv.getArgument(0);
            if (m.getId() == null) m.setId(UUID.randomUUID());
            if (m.getCreatedAt() == null) m.setCreatedAt(NOW);
            return m;
        });
    }

    @Test
    void appConstantsMinimumMatchesDefaultMintPropertiesMinimum() {
        assertEquals(new BigDecimal("1000000.00"), AppConstants.MIN_MINT_AMOUNT);
        assertEquals(new BigDecimal("1000000.00"), new MintProperties(
                null, null, null, null, null, false, null, null).minimumAmountKes());
    }

    @Test
    void requestMint_Success_CreatesPaymentPendingWithNoFakeTxIdsAndOutboxOnly() {
        var result = service.requestMintWithResult(userId, request, "client-key-1");

        assertTrue(result.created());
        assertNotNull(result.response().getRequestId());
        assertEquals(MintStatus.PAYMENT_PENDING, result.response().getStatus());
        assertEquals(0, new BigDecimal("1000000.00").compareTo(result.response().getAmountKes()));
        assertNotNull(result.response().getPaymentReference());
        assertTrue(result.response().getPaymentReference().startsWith("KESY-"));
        assertEquals(21, result.response().getPaymentReference().length());
        assertEquals(NOW.plus(Duration.ofHours(24)), result.response().getPaymentExpiresAt());
        assertNull(result.response().getTransactionId());

        ArgumentCaptor<Mint> mintCaptor = ArgumentCaptor.forClass(Mint.class);
        verify(mintRepository, times(1)).save(mintCaptor.capture());
        Mint saved = mintCaptor.getValue();
        assertNull(saved.getTreasuryTransactionId(), "must never fabricate treasuryTransactionId");
        assertNull(saved.getTokensMinted(), "tokensMinted only set after real chain confirmation");
        assertEquals(0, new BigDecimal("1000000.00000000").compareTo(saved.getTokensAmount()));
        assertEquals("client-key-1", saved.getClientIdempotencyKey());
        assertNotNull(saved.getClientRequestHash());

        verify(auditService).record(eq(saved), isNull(), eq(MintStatus.REQUESTED), eq("CREATED"),
                eq(userId), eq("USER"), isNull(), isNull(), anyMap());
        verify(auditService).record(eq(saved), eq(MintStatus.REQUESTED), eq("PAYMENT_WINDOW_STARTED"),
                eq(userId), eq("USER"), isNull(), isNull(), anyMap());

        verify(notificationOutboxService).enqueueForUser(eq(user),
                eq(OutboxEventType.MINT_STATUS_CHANGED),
                argThat(vars -> "PAYMENT_PENDING".equals(vars.get("status"))
                        && String.valueOf(vars.get("notes")).contains(saved.getPaymentReference())
                        && vars.get("transactionId") == null),
                eq("mint-created:" + saved.getId()));
        verify(entityManager).find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
    }

    @Test
    void requestMint_ComputesTokensUsingConfiguredRateDistinctFromKes() {
        properties = new MintProperties(new BigDecimal("1000000.00"), new BigDecimal("0.25"),
                "testnet", Duration.ofHours(12), Duration.ofMinutes(15), false, Duration.ofSeconds(30), "");
        Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
        MintRequestService customService = new MintRequestService(mintRepository, userRepository,
                walletRepository, notificationOutboxService, new MintStateMachine(), auditService, properties, clock);
        ReflectionTestUtils.setField(customService, "entityManager", entityManager);

        var result = customService.requestMintWithResult(userId, request, null);
        assertTrue(result.created());
        ArgumentCaptor<Mint> captor = ArgumentCaptor.forClass(Mint.class);
        verify(mintRepository).save(captor.capture());
        assertEquals(0, new BigDecimal("250000.00000000").compareTo(captor.getValue().getTokensAmount()));
        assertEquals(0, new BigDecimal("1000000.00").compareTo(captor.getValue().getAmountKes()));
    }

    @Test
    void requestMint_RejectsBelowMinimumBoundaryStale150ZeroNegativeAndScaleOverflow() {
        for (String bad : List.of("150", "999999.99", "0", "-1000000.00", "1000000.001")) {
            request.setAmountKes(new BigDecimal(bad));
            assertThrows(InvalidMintAmountException.class,
                    () -> service.requestMint(userId, request, null), "expected rejection for " + bad);
        }
        verify(mintRepository, never()).save(any());
    }

    @Test
    void requestMint_RejectsHugeOverflowAndExcessIntegerDigits() {
        for (String bad : List.of("99999999999999999999.99", "999999999999.00", "99999999999.999999999")) {
            request.setAmountKes(new BigDecimal(bad));
            assertThrows(InvalidMintAmountException.class, () -> service.requestMint(userId, request));
        }
        verify(mintRepository, never()).save(any());
    }

    @Test
    void requestMint_AllowsBoundaryAmountWithTrailingZeros() {
        request.setAmountKes(new BigDecimal("1000000.00"));
        var result = service.requestMintWithResult(userId, request, null);
        assertTrue(result.created());
        assertEquals(new BigDecimal("1000000.00").scale(), result.response().getAmountKes().scale());
    }

    @Test
    void requestMint_UnverifiedWalletRejected() {
        wallet.setStatus(WalletStatus.PENDING_VERIFICATION);
        wallet.setVerifiedAt(null);
        assertThrows(WalletNotVerifiedException.class, () -> service.requestMint(userId, request));

        wallet.setStatus(WalletStatus.REVOKED);
        wallet.setVerifiedAt(NOW);
        assertThrows(WalletNotVerifiedException.class, () -> service.requestMint(userId, request));
        verify(mintRepository, never()).save(any());
    }

    @Test
    void requestMint_SomeoneElsesWalletRejected() {
        User other = User.builder().id(UUID.randomUUID()).build();
        wallet.setUser(other);
        assertThrows(WalletMismatchException.class, () -> service.requestMint(userId, request));
    }

    @Test
    void requestMint_WrongNetworkRejectedAndAliasesNormalized() {
        wallet.setNetwork("hedera-mainnet");
        assertThrows(WalletMismatchException.class, () -> service.requestMint(userId, request));

        wallet.setNetwork("testnet");
        var result = service.requestMintWithResult(userId, request, null);
        assertTrue(result.created());
    }

    @Test
    void requestMint_WalletNotFoundAndKycNotVerifiedAndDisabledUser() {
        when(walletRepository.findById(walletId)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> service.requestMint(userId, request));

        when(walletRepository.findById(walletId)).thenReturn(Optional.of(wallet));
        user.setKycStatus(KycStatus.PENDING);
        assertThrows(KycNotVerifiedException.class, () -> service.requestMint(userId, request));

        user.setKycStatus(KycStatus.VERIFIED);
        user.setEnabled(false);
        assertThrows(KycNotVerifiedException.class, () -> service.requestMint(userId, request));
        verify(mintRepository, never()).save(any());
    }

    @Test
    void requestMint_UserNotFoundWhenEntityManagerReturnsNull() {
        when(entityManager.find(eq(User.class), eq(userId), eq(LockModeType.PESSIMISTIC_WRITE)))
                .thenReturn(null);
        assertThrows(ResourceNotFoundException.class, () -> service.requestMint(userId, request));
    }

    @Test
    void requestMint_IdempotencyKeySamePayloadReturnsExistingWithoutSecondSaveOrEmail() {
        UUID mintId = UUID.randomUUID();
        BigDecimal amount = new BigDecimal("1000000.00");
        String hash = MintConventions.sha256Hex(amount.toPlainString() + "|" + walletId);
        Mint existing = Mint.builder()
                .id(mintId).user(user).wallet(wallet).amountKes(amount).tokensAmount(amount)
                .status(MintStatus.PAYMENT_PENDING).paymentReference("KESY-ABCDEF1234567890")
                .paymentExpiresAt(NOW.plusSeconds(3600)).clientIdempotencyKey("key-123")
                .clientRequestHash(hash).createdAt(NOW).build();
        when(mintRepository.findByUserIdAndClientIdempotencyKey(userId, "key-123"))
                .thenReturn(Optional.of(existing));

        var result = service.requestMintWithResult(userId, request, "key-123");
        assertFalse(result.created());
        assertEquals(mintId, result.response().getRequestId());
        assertEquals("KESY-ABCDEF1234567890", result.response().getPaymentReference());
        verify(mintRepository, never()).save(any());
        verifyNoInteractions(notificationOutboxService);
    }

    @Test
    void requestMint_IdempotencyKeyDifferentPayloadThrows409AndInvalidHeaderThrows400() {
        Mint existing = Mint.builder().id(UUID.randomUUID()).clientRequestHash("different-hash")
                .status(MintStatus.PAYMENT_PENDING).build();
        when(mintRepository.findByUserIdAndClientIdempotencyKey(userId, "key-123"))
                .thenReturn(Optional.of(existing));

        assertThrows(ConflictException.class, () -> service.requestMint(userId, request, "key-123"));
        assertThrows(BadRequestException.class, () -> service.requestMint(userId, request, "bad key with spaces"));
        assertThrows(BadRequestException.class, () -> service.requestMint(userId, request, "   "));
        assertThrows(BadRequestException.class,
                () -> service.requestMint(userId, request, "a".repeat(129)));
    }

    @Test
    void getMintStatus_ReturnsZeroTokensMintedBeforeMintingAndNullCompletedDateUntilCompleted() {
        UUID mintId = UUID.randomUUID();
        Mint mint = Mint.builder().id(mintId).user(user).wallet(wallet)
                .amountKes(new BigDecimal("1000000.00")).tokensAmount(new BigDecimal("1000000.00000000"))
                .status(MintStatus.PAYMENT_PENDING).createdAt(NOW.minusSeconds(60)).build();
        when(mintRepository.findByUserIdAndId(userId, mintId)).thenReturn(Optional.of(mint));

        MintStatusResponse pending = service.getMintStatus(userId, mintId);
        assertEquals(0, BigDecimal.ZERO.compareTo(pending.getTokensMinted()));
        assertNull(pending.getDateCompleted());
        assertEquals(mint.getCreatedAt(), pending.getDateInitiated());

        mint.setStatus(MintStatus.FAILED);
        assertNull(service.getMintStatus(userId, mintId).getDateCompleted(),
                "FAILED uncompleted mint must not fabricate dateCompleted from createdAt");

        Instant completedAt = NOW.minusSeconds(10);
        mint.setStatus(MintStatus.COMPLETED);
        mint.setCompletedAt(completedAt);
        mint.setTokensMinted(new BigDecimal("1000000.00000000"));
        MintStatusResponse completed = service.getMintStatus(userId, mintId);
        assertEquals(completedAt, completed.getDateCompleted());
        assertEquals(0, mint.getTokensMinted().compareTo(completed.getTokensMinted()));
    }

    @Test
    void getAllMintsForUser_IsBoundedToLatest100() {
        Mint mint = Mint.builder().id(UUID.randomUUID()).wallet(wallet).amountKes(new BigDecimal("1000000.00"))
                .status(MintStatus.PAYMENT_PENDING).dateInitiated(java.time.LocalDate.of(2026, 12, 29)).build();
        when(mintRepository.findByUser(eq(user), any(Pageable.class))).thenReturn(List.of(mint));

        List<MintResponseDto> list = service.getAllMintsForUser(userId);
        assertEquals(1, list.size());
        assertEquals("0.0.12345", list.get(0).getWalletAddress());
        verify(mintRepository).findByUser(eq(user), argThat(p -> p.getPageSize() == 100));
    }
}
