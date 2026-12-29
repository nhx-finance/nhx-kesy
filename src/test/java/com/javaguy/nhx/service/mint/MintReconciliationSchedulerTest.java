package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.properties.MintProperties;
import com.javaguy.nhx.config.properties.SdkProperties;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.MintAuditEvent;
import com.javaguy.nhx.model.entity.MintExecutionAttempt;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.model.enums.ExecutionAttemptStatus;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.model.enums.MintStep;
import com.javaguy.nhx.repository.MintAuditEventRepository;
import com.javaguy.nhx.repository.MintExecutionAttemptRepository;
import com.javaguy.nhx.repository.MintRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class MintReconciliationSchedulerTest {

    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");

    @Mock private MintRepository mintRepository;
    @Mock private MintAuditEventRepository auditEventRepository;
    @Mock private MintExecutionAttemptRepository attemptRepository;
    @Mock private MintAuditService auditService;
    @Mock private NotificationOutboxService outboxService;
    @Mock private AdminMintService adminMintService;
    @Mock private PaymentConfirmationService paymentConfirmationService;

    private Map<UUID, MintExecutionAttempt> attempts;
    private Mint mint;
    private UUID mintId;

    @BeforeEach
    void setUp() {
        attempts = new HashMap<>();
        mintId = UUID.randomUUID();
        User user = User.builder().id(UUID.randomUUID()).email("u@test.com").build();
        Wallet wallet = Wallet.builder().id(UUID.randomUUID()).user(user).walletAddress("0.0.42424")
                .network("hedera-testnet").build();
        mint = Mint.builder().id(mintId).user(user).wallet(wallet)
                .amountKes(new BigDecimal("1000000.00")).tokensAmount(new BigDecimal("1000000.00000000"))
                .status(MintStatus.MINT_SUBMITTED).createdAt(NOW.minus(Duration.ofHours(1))).build();

        when(attemptRepository.save(any(MintExecutionAttempt.class))).thenAnswer(inv -> {
            MintExecutionAttempt a = inv.getArgument(0);
            attempts.put(a.getId(), a);
            return a;
        });
        when(attemptRepository.findById(any(UUID.class))).thenAnswer(inv ->
                Optional.ofNullable(attempts.get(inv.getArgument(0))));
        when(attemptRepository.findByIdForUpdate(any(UUID.class))).thenAnswer(inv ->
                Optional.ofNullable(attempts.get(inv.getArgument(0))));
        when(attemptRepository.findByStatusInAndNextPollAtLessThanEqualOrderByNextPollAtAsc(
                any(), any(), any())).thenAnswer(inv ->
                attempts.values().stream()
                        .filter(a -> a.getStatus() == ExecutionAttemptStatus.IN_FLIGHT
                                || a.getStatus() == ExecutionAttemptStatus.UNKNOWN)
                        .filter(a -> !a.getNextPollAt().isAfter(NOW))
                        .limit(50).toList());
        when(mintRepository.findByIdForUpdate(mintId)).thenReturn(Optional.of(mint));
        when(auditService.record(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(MintAuditEvent.builder().id(UUID.randomUUID()).build());
        when(paymentConfirmationService.findExpiredPaymentPendingIds(anyInt())).thenReturn(List.of());
    }

    private void seedAttempt(Instant startedAt, ExecutionAttemptStatus status) {
        UUID id = UUID.randomUUID();
        attempts.put(id, MintExecutionAttempt.builder()
                .id(id).mint(mint).step(MintStep.MINT)
                .idempotencyKey("kesy-mint-" + mintId)
                .requestHash("a".repeat(64)).status(status).attemptCount(1)
                .startedAt(startedAt).nextPollAt(NOW.minusSeconds(1)).version(0).build());
    }

    private MintReconciliationScheduler scheduler(SdkProperties sdkProps) {
        MintProperties mintProps = new MintProperties(new BigDecimal("1000000.00"), BigDecimal.ONE,
                "hedera-testnet", Duration.ofHours(24), Duration.ofMinutes(15), true, Duration.ofSeconds(30), "");
        MintExecutionTransactions tx = new MintExecutionTransactions(mintRepository, attemptRepository,
                new MintStateMachine(), auditService, outboxService, mintProps, sdkProps,
                Clock.fixed(NOW, ZoneOffset.UTC), tools.jackson.databind.json.JsonMapper.builder().build());
        return new MintReconciliationScheduler(adminMintService, tx, paymentConfirmationService, sdkProps);
    }

    private SdkProperties sdkProps(boolean idempotencyGuaranteed) {
        return new SdkProperties("http://sdk.local", "key", Duration.ofSeconds(5), Duration.ofSeconds(20),
                "/api/operations/{key}", idempotencyGuaranteed);
    }

    @Test
    void timeoutThenStatusLookupConfirmsWithRealChainTxIdWithoutSecondMintPost() {
        seedAttempt(NOW.minus(Duration.ofSeconds(120)), ExecutionAttemptStatus.UNKNOWN);
        when(adminMintService.getOperationStatus("kesy-mint-" + mintId)).thenReturn(
                SdkOperationStatus.known("CONFIRMED", "0.0.777@1700000000.1", new BigDecimal("1000000"), "{}"));

        scheduler(sdkProps(false)).reconcileBatch();

        assertEquals(MintStatus.MINT_CONFIRMED, mint.getStatus());
        assertEquals("0.0.777@1700000000.1", mint.getMintTransactionId());
        assertEquals(0, mint.getTokensMinted().compareTo(mint.getTokensAmount()));
        verify(adminMintService, never()).mint(anyString(), anyString());
        verify(outboxService, times(1)).enqueueForUser(eq(mint.getUser()), any(),
                argThat(v -> "MINT_CONFIRMED".equals(v.get("status"))), anyString());
    }

    @Test
    void notFoundWithIdempotencyGuaranteedFalseNeverRePostsAndTimeoutFlagsReconciliationNotFailed() {
        seedAttempt(NOW.minus(Duration.ofMinutes(20)), ExecutionAttemptStatus.UNKNOWN);
        when(adminMintService.getOperationStatus(anyString()))
                .thenReturn(SdkOperationStatus.notFoundStatus());

        scheduler(sdkProps(false)).reconcileBatch();

        verify(adminMintService, never()).mint(anyString(), anyString());
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, mint.getStatus(), "never mark FAILED on timeout");
        assertEquals(MintStatus.MINT_SUBMITTED, mint.getStatusBeforeReconciliation());
        assertEquals("EXECUTION_OUTCOME_UNKNOWN_TIMEOUT", mint.getFailureReason());
        assertNotEquals(MintStatus.FAILED, mint.getStatus());
    }

    @Test
    void notFoundBeforeTimeoutKeepsPollingWithoutRePostWhenIdempotencyNotGuaranteed() {
        seedAttempt(NOW.minus(Duration.ofMinutes(2)), ExecutionAttemptStatus.IN_FLIGHT);
        when(adminMintService.getOperationStatus(anyString()))
                .thenReturn(SdkOperationStatus.notFoundStatus());

        scheduler(sdkProps(false)).reconcileBatch();

        verify(adminMintService, never()).mint(anyString(), anyString());
        assertEquals(MintStatus.MINT_SUBMITTED, mint.getStatus());
        assertEquals(ExecutionAttemptStatus.UNKNOWN, attempts.values().iterator().next().getStatus());
        assertTrue(attempts.values().iterator().next().getNextPollAt().isAfter(NOW));
    }

    @Test
    void notFoundWithIdempotencyGuaranteedTrueRePostsUsingExactSamePersistedKey() {
        seedAttempt(NOW.minus(Duration.ofMinutes(2)), ExecutionAttemptStatus.UNKNOWN);
        when(adminMintService.getOperationStatus(anyString()))
                .thenReturn(SdkOperationStatus.notFoundStatus());
        when(adminMintService.mint(eq("1000000"), eq("kesy-mint-" + mintId))).thenAnswer(inv -> {
            assertEquals("kesy-mint-" + mintId, inv.getArgument(1));
            return "{\"status\":\"CONFIRMED\",\"transactionId\":\"0.0.888@1700.1\",\"amount\":\"1000000\"}";
        });

        scheduler(sdkProps(true)).reconcileBatch();

        ArgumentCaptor<String> keyCaptor = ArgumentCaptor.forClass(String.class);
        verify(adminMintService, times(1)).mint(eq("1000000"), keyCaptor.capture());
        assertEquals("kesy-mint-" + mintId, keyCaptor.getValue());
        assertEquals(MintStatus.MINT_CONFIRMED, mint.getStatus());
        assertEquals("0.0.888@1700.1", mint.getMintTransactionId());
        assertEquals(2, attempts.values().iterator().next().getAttemptCount());
    }

    @Test
    void statusLookupOutageTreatedAsUnknownNeverRePostsAndRespectsTimeout() {
        seedAttempt(NOW.minus(Duration.ofMinutes(2)), ExecutionAttemptStatus.IN_FLIGHT);
        when(adminMintService.getOperationStatus(anyString()))
                .thenThrow(new com.javaguy.nhx.exception.custom.SdkAmbiguousOutcomeException("503", null));

        scheduler(sdkProps(true)).reconcileBatch();
        verify(adminMintService, never()).mint(anyString(), anyString());
        assertEquals(MintStatus.MINT_SUBMITTED, mint.getStatus());
        assertEquals(ExecutionAttemptStatus.UNKNOWN, attempts.values().iterator().next().getStatus());
    }

    @Test
    void transferTimeoutConfirmationCompletesMintWithRealTxAndDbWalletInvariant() {
        mint.setStatus(MintStatus.TRANSFER_SUBMITTED);
        mint.setMintTransactionId("0.0.777@1.1");
        mint.setTokensMinted(new BigDecimal("1000000.00000000"));
        UUID attemptId = UUID.randomUUID();
        attempts.put(attemptId, MintExecutionAttempt.builder()
                .id(attemptId).mint(mint).step(MintStep.TRANSFER)
                .idempotencyKey("kesy-transfer-" + mintId).requestHash("b".repeat(64))
                .status(ExecutionAttemptStatus.UNKNOWN).attemptCount(1)
                .startedAt(NOW.minusSeconds(40)).nextPollAt(NOW.minusSeconds(1)).version(0).build());
        when(adminMintService.getOperationStatus("kesy-transfer-" + mintId)).thenReturn(
                SdkOperationStatus.known("SUCCESS", "0.0.999@1700.5", null, "{}"));

        scheduler(sdkProps(false)).reconcileBatch();

        assertEquals(MintStatus.COMPLETED, mint.getStatus());
        assertEquals("0.0.999@1700.5", mint.getTransferTransactionId());
        assertEquals(NOW, mint.getCompletedAt());
        verify(adminMintService, never()).transfer(anyString(), anyString(), anyString());
    }
}
