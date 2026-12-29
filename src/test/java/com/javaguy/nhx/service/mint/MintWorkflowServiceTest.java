package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.properties.MintProperties;
import com.javaguy.nhx.config.properties.SdkProperties;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ForbiddenException;
import com.javaguy.nhx.exception.custom.InvalidMintStatusTransitionException;
import com.javaguy.nhx.exception.custom.SdkAmbiguousOutcomeException;
import com.javaguy.nhx.exception.custom.SdkDefinitiveRejectionException;
import com.javaguy.nhx.model.dto.request.ApproveMintRequest;
import com.javaguy.nhx.model.dto.request.ReconcileMintRequest;
import com.javaguy.nhx.model.dto.request.RejectMintRequest;
import com.javaguy.nhx.model.dto.response.MintWorkflowResponse;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.MintAuditEvent;
import com.javaguy.nhx.model.entity.MintExecutionAttempt;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.model.enums.ExecutionAttemptStatus;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.model.enums.MintStep;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.model.enums.WalletStatus;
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
import java.time.LocalDate;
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
class MintWorkflowServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");

    @Mock private MintRepository mintRepository;
    @Mock private MintAuditEventRepository auditEventRepository;
    @Mock private MintExecutionAttemptRepository attemptRepository;
    @Mock private MintAuditService auditService;
    @Mock private NotificationOutboxService outboxService;
    @Mock private AdminMintService adminMintService;

    private MintWorkflowService workflowService;
    private MintExecutionService executionService;
    private MintExecutionTransactions executionTransactions;
    private Clock clock;

    private Mint mint;
    private UUID mintId;
    private UUID userId;
    private UUID approverId = UUID.randomUUID();
    private UUID executorId = UUID.randomUUID();
    private final Map<UUID, MintExecutionAttempt> attempts = new HashMap<>();
    private final List<MintAuditEvent> savedAudits = new ArrayList<>();

    @BeforeEach
    void setUp() {
        clock = Clock.fixed(NOW, ZoneOffset.UTC);
        userId = UUID.randomUUID();
        User user = User.builder().id(userId).email("owner@test.com").kycStatus(com.javaguy.nhx.model.enums.KycStatus.VERIFIED).build();
        Wallet wallet = Wallet.builder().id(UUID.randomUUID()).user(user).walletAddress("0.0.98765")
                .network("hedera-testnet").status(WalletStatus.ACTIVE).verifiedAt(NOW.minusSeconds(60)).build();
        mintId = UUID.randomUUID();
        mint = Mint.builder().id(mintId).user(user).wallet(wallet)
                .amountKes(new BigDecimal("1000000.00")).tokensAmount(new BigDecimal("1000000.00000000"))
                .status(MintStatus.PAYMENT_CONFIRMED).paymentReference("KESY-REF1")
                .providerReceipt("RCPT-1").paidAmountKes(new BigDecimal("1000000.00"))
                .dateInitiated(LocalDate.of(2026, 12, 29)).createdAt(NOW.minusSeconds(120)).version(3L).build();

        when(mintRepository.findByIdForUpdate(mintId)).thenReturn(Optional.of(mint));
        when(attemptRepository.save(any(MintExecutionAttempt.class))).thenAnswer(inv -> {
            MintExecutionAttempt a = inv.getArgument(0);
            attempts.put(a.getId(), a);
            return a;
        });
        when(attemptRepository.findByMintIdAndStep(eq(mintId), any(MintStep.class))).thenAnswer(inv ->
                Optional.ofNullable(attempts.values().stream()
                        .filter(a -> a.getStep() == inv.getArgument(1)).findFirst().orElse(null)));
        when(attemptRepository.findById(any(UUID.class))).thenAnswer(inv ->
                Optional.ofNullable(attempts.get(inv.getArgument(0))));
        when(attemptRepository.findByIdForUpdate(any(UUID.class))).thenAnswer(inv ->
                Optional.ofNullable(attempts.get(inv.getArgument(0))));
        when(auditService.record(any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
            MintAuditEvent event = MintAuditEvent.builder()
                    .id(UUID.randomUUID()).eventType(inv.getArgument(2)).reason(inv.getArgument(6))
                    .createdAt(NOW).build();
            savedAudits.add(event);
            return event;
        });

        MintProperties mintProps = new MintProperties(new BigDecimal("1000000.00"), BigDecimal.ONE,
                "hedera-testnet", Duration.ofHours(24), Duration.ofMinutes(15), false, Duration.ofSeconds(30), "");
        SdkProperties sdkProps = new SdkProperties("http://sdk.local", "key", Duration.ofSeconds(5),
                Duration.ofSeconds(20), "/api/operations/{key}", false);

        workflowService = new MintWorkflowService(mintRepository, auditEventRepository, attemptRepository,
                new MintStateMachine(), auditService, outboxService, mintProps, clock);
        executionTransactions = new MintExecutionTransactions(mintRepository, attemptRepository,
                new MintStateMachine(), auditService, outboxService, mintProps, sdkProps, clock,
                tools.jackson.databind.json.JsonMapper.builder().build());
        executionService = new MintExecutionService(executionTransactions, adminMintService);
    }

    @Test
    void approveRequiresPaymentConfirmedStatusAndVerifiedReceipt() {
        for (MintStatus bad : List.of(MintStatus.REQUESTED, MintStatus.PAYMENT_PENDING, MintStatus.APPROVED)) {
            mint.setStatus(bad);
            assertThrows(InvalidMintStatusTransitionException.class,
                    () -> workflowService.approve(mintId, approverId, new ApproveMintRequest("ok", null)));
        }
        mint.setStatus(MintStatus.PAYMENT_CONFIRMED);
        mint.setProviderReceipt(null);
        assertThrows(InvalidMintStatusTransitionException.class,
                () -> workflowService.approve(mintId, approverId, new ApproveMintRequest("ok", null)));
        verifyNoInteractions(adminMintService);
    }

    @Test
    void approveRecordsApproverApprovedAtVersionGuardAndNeverEmailsInternalNotes() {
        String internalNotes = "INTERNAL-CONFIDENTIAL-TREASURY-NOTE";
        MintWorkflowResponse resp = workflowService.approve(mintId, approverId,
                new ApproveMintRequest(internalNotes, 3L));

        assertEquals(MintStatus.APPROVED, resp.status());
        assertEquals(approverId, resp.approverId());
        assertEquals(NOW, resp.approvedAt());

        ArgumentCaptor<String> reasonCaptor = ArgumentCaptor.forClass(String.class);
        verify(auditService, atLeastOnce()).record(any(), any(), eq("MINT_APPROVED"), eq(approverId),
                eq("ADMIN"), isNull(), reasonCaptor.capture(), anyMap());
        assertEquals(internalNotes, reasonCaptor.getValue());
        verify(outboxService).enqueueForUser(eq(mint.getUser()), eq(OutboxEventType.MINT_STATUS_CHANGED),
                argThat(vars -> !String.valueOf(vars.get("notes")).contains(internalNotes)),
                anyString());

        assertThrows(ConflictException.class, () -> workflowService.approve(mintId,
                approverId, new ApproveMintRequest(null, 999L)));
    }

    @Test
    void rejectAllowedFromPaymentConfirmedFlagsRefundRequiredAndSendsCustomerReason() {
        mint.setStatus(MintStatus.PAYMENT_CONFIRMED);
        MintWorkflowResponse resp = workflowService.reject(mintId, approverId,
                new RejectMintRequest("Customer cancelled order", null));

        assertEquals(MintStatus.REJECTED, resp.status());
        assertEquals("Customer cancelled order", resp.rejectionReason());
        assertFalse(stateMachineCanRejectApproved(mint));

        ArgumentCaptor<Map<String, Object>> metaCaptor = ArgumentCaptor.forClass(Map.class);
        verify(auditService).record(eq(mint), eq(MintStatus.PAYMENT_CONFIRMED), eq("MINT_REJECTED"),
                eq(approverId), eq("ADMIN"), isNull(), eq("Customer cancelled order"), metaCaptor.capture());
        assertEquals(Boolean.TRUE, metaCaptor.getValue().get("refundRequired"));
        verify(outboxService).enqueueForUser(eq(mint.getUser()), any(),
                argThat(vars -> "Customer cancelled order".equals(vars.get("notes"))), anyString());
    }

    private boolean stateMachineCanRejectApproved(Mint m) {
        return new MintStateMachine().canTransition(MintStatus.APPROVED, MintStatus.REJECTED);
    }

    @Test
    void reconcileOnlyFromReconciliationRequiredWithEvidenceGuards() {
        assertThrows(InvalidMintStatusTransitionException.class, () -> workflowService.reconcile(mintId,
                approverId, new ReconcileMintRequest(MintStatus.APPROVED, null, "manual")));

        mint.setStatus(MintStatus.RECONCILIATION_REQUIRED);
        assertThrows(ConflictException.class, () -> workflowService.reconcile(mintId, approverId,
                new ReconcileMintRequest(MintStatus.COMPLETED, null, "force complete")));
        assertThrows(ConflictException.class, () -> workflowService.reconcile(mintId, approverId,
                new ReconcileMintRequest(MintStatus.MINT_CONFIRMED, null, "force mint confirmed")));

        mint.setTransferTransactionId("0.0.999@1700000000.000000002");
        MintWorkflowResponse resp = workflowService.reconcile(mintId, approverId,
                new ReconcileMintRequest(MintStatus.COMPLETED, mint.getVersion(), "verified on mirror node"));
        assertEquals(MintStatus.COMPLETED, resp.status());
        assertEquals(approverId, mint.getReconciledBy());
        assertEquals(NOW, mint.getReconciledAt());
        assertNull(mint.getStatusBeforeReconciliation());
    }

    @Test
    void fourEyesApproverCannotExecuteOwnApprovedMintAndSdkNeverCalled() {
        mint.setStatus(MintStatus.APPROVED);
        mint.setApproverId(approverId);
        mint.setApprovedAt(NOW);
        assertThrows(ForbiddenException.class,
                () -> executionService.execute(mintId, approverId, null));
        verifyNoInteractions(adminMintService);
        assertTrue(attempts.isEmpty());
        assertEquals(MintStatus.APPROVED, mint.getStatus());
    }

    @Test
    void executionPersistsAttemptBeforeHttpIsIdempotentOnRepeatClickAndRecoversUnknownOutcome() {
        mint.setStatus(MintStatus.APPROVED);
        mint.setApproverId(approverId);
        mint.setApprovedAt(NOW);

        when(adminMintService.mint(anyString(), anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(1);
            assertFalse(attempts.isEmpty(), "attempt row must be saved before SDK HTTP POST");
            assertEquals(MintStatus.MINT_SUBMITTED, mint.getStatus());
            assertEquals("kesy-mint-" + mintId, key);
            throw new SdkAmbiguousOutcomeException("Read timed out", null);
        });

        MintWorkflowResponse first = executionService.execute(mintId, executorId, null);
        assertEquals(MintStatus.MINT_SUBMITTED, first.status(), "timeout must keep MINT_SUBMITTED, never FAILED");
        assertNull(mint.getMintTransactionId());
        assertNull(mint.getTokensMinted());

        MintExecutionAttempt attempt = attempts.values().iterator().next();
        assertEquals("kesy-mint-" + mintId, attempt.getIdempotencyKey());
        assertEquals(ExecutionAttemptStatus.UNKNOWN, attempt.getStatus());
        assertEquals(1, attempt.getAttemptCount());

        // Repeated execute click while submitted does NOT call SDK POST again
        MintWorkflowResponse repeated = executionService.execute(mintId, executorId, null);
        assertEquals(MintStatus.MINT_SUBMITTED, repeated.status());
        verify(adminMintService, times(1)).mint(anyString(), anyString());

        // Status lookup reconciliation confirms with real chain tx id
        MintWorkflowResponse confirmed = executionTransactions.recordChainConfirmation(
                attempt.getId(), "0.0.555@1700000000.000000001", mint.getTokensAmount(), "{\"status\":\"CONFIRMED\"}");
        assertEquals(MintStatus.MINT_CONFIRMED, confirmed.status());
        assertEquals("0.0.555@1700000000.000000001", confirmed.mintTransactionId());
        assertEquals(0, mint.getTokensAmount().compareTo(mint.getTokensMinted()));
        assertEquals(ExecutionAttemptStatus.SUCCEEDED, attempt.getStatus());

        // Replay of same chain confirmation is a no-op for audit/outbox
        executionTransactions.recordChainConfirmation(attempt.getId(),
                "0.0.555@1700000000.000000001", mint.getTokensAmount(), "{\"status\":\"CONFIRMED\"}");
        verify(outboxService, times(1)).enqueueForUser(eq(mint.getUser()), any(),
                argThat(v -> "MINT_CONFIRMED".equals(v.get("status"))), eq("mint-confirmed:" + mintId));

        // Transfer leg: different executor executes transfer using DB wallet address and expected token amount
        UUID transferExecutor = UUID.randomUUID();
        when(adminMintService.transfer(anyString(), anyString(), anyString())).thenReturn(
                "{\"status\":\"CONFIRMED\",\"transactionId\":\"0.0.555@1700000001.000000009\",\"amount\":\"1000000\"}");
        MintWorkflowResponse completed = executionService.execute(mintId, transferExecutor, null);

        assertEquals(MintStatus.COMPLETED, completed.status());
        assertEquals("0.0.555@1700000001.000000009", completed.transferTransactionId());
        assertEquals(NOW, completed.completedAt());
        assertEquals(LocalDate.of(2026, 12, 29).plusDays(45), mint.getRestrictionEndDate());
        verify(adminMintService).transfer(eq("1000000"), eq("0.0.98765"), eq("kesy-transfer-" + mintId));
        assertEquals(2, attempts.size());

        // Execute after completion is idempotent and makes no further HTTP calls
        MintWorkflowResponse again = executionService.execute(mintId, transferExecutor, null);
        assertEquals(MintStatus.COMPLETED, again.status());
        verify(adminMintService, times(1)).transfer(anyString(), anyString(), anyString());
    }

    @Test
    void pendingSdkResponseKeepsSubmittedAndStoresTxOnAttemptOnly() {
        mint.setStatus(MintStatus.APPROVED);
        mint.setApproverId(approverId);
        mint.setApprovedAt(NOW);
        when(adminMintService.mint(anyString(), anyString())).thenReturn(
                "{\"status\":\"PENDING\",\"transactionId\":\"0.0.1@123.1\"}");

        MintWorkflowResponse resp = executionService.execute(mintId, executorId, null);
        assertEquals(MintStatus.MINT_SUBMITTED, resp.status());
        assertNull(mint.getMintTransactionId(), "chain tx id must not be marked confirmed until confirmed status");
        MintExecutionAttempt attempt = attempts.values().iterator().next();
        assertEquals(ExecutionAttemptStatus.IN_FLIGHT, attempt.getStatus());
        assertEquals("0.0.1@123.1", attempt.getTransactionId());
    }

    @Test
    void definitive4xxMovesSubmittedMintToReconciliationRequiredNotFailed() {
        mint.setStatus(MintStatus.APPROVED);
        mint.setApproverId(approverId);
        mint.setApprovedAt(NOW);
        when(adminMintService.mint(anyString(), anyString()))
                .thenThrow(new SdkDefinitiveRejectionException(400, "SDK rejected operation with HTTP 400", null));

        MintWorkflowResponse resp = executionService.execute(mintId, executorId, null);
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, resp.status());
        assertEquals(MintStatus.MINT_SUBMITTED, mint.getStatusBeforeReconciliation());
        assertEquals("SDK_REJECTED_HTTP_400", mint.getFailureReason());
        assertEquals(ExecutionAttemptStatus.FAILED_FINAL,
                attempts.values().iterator().next().getStatus());
    }

    @Test
    void mismatchedConfirmedTokenAmountBlocksTransferAndFlagsReconciliation() {
        mint.setStatus(MintStatus.MINT_CONFIRMED);
        mint.setApproverId(approverId);
        mint.setApprovedAt(NOW);
        mint.setTokensMinted(new BigDecimal("999.00000000"));
        mint.setMintTransactionId("0.0.1@123.1");

        MintWorkflowResponse resp = executionService.execute(mintId, executorId, null);
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, resp.status());
        assertEquals(MintStatus.MINT_CONFIRMED, mint.getStatusBeforeReconciliation());
        assertEquals("MINTED_AMOUNT_MISMATCH", mint.getFailureReason());
        verify(adminMintService, never()).transfer(anyString(), anyString(), anyString());
    }

    @Test
    void reconcileToApprovedCannotSkipPaymentBecauseOnlyFromReconciliationRequired() {
        mint.setStatus(MintStatus.PAYMENT_PENDING);
        assertThrows(InvalidMintStatusTransitionException.class, () -> workflowService.reconcile(mintId,
                approverId, new ReconcileMintRequest(MintStatus.APPROVED, null, "try skip")));
        assertEquals(MintStatus.PAYMENT_PENDING, mint.getStatus());
    }


    @Test
    void reconcileNeverSynthesizesApprovedOrSubmittedStatesEvenWhenEvidenceFieldsSet() {
        mint.setStatus(MintStatus.RECONCILIATION_REQUIRED);
        mint.setProviderReceipt("RCPT-FORGED");
        mint.setPaidAmountKes(mint.getAmountKes());
        mint.setMintTransactionId("0.0.555@1700000000.000000001");
        mint.setTransferTransactionId("0.0.555@1700000001.000000002");

        for (MintStatus forbidden : List.of(MintStatus.APPROVED, MintStatus.MINT_SUBMITTED, MintStatus.TRANSFER_SUBMITTED)) {
            assertThrows(InvalidMintStatusTransitionException.class, () -> workflowService.reconcile(
                    mintId, approverId, new ReconcileMintRequest(forbidden, null, "try bypass")));
        }
        assertNull(mint.getApproverId());
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, mint.getStatus());
    }

    @Test
    void reconcileEvidenceBoundTargetsRequireMatchingReceiptAmountOrTokensAndValidPriorState() {
        mint.setStatus(MintStatus.RECONCILIATION_REQUIRED);
        mint.setStatusBeforeReconciliation(MintStatus.PAYMENT_PENDING);
        mint.setProviderReceipt(null);
        assertThrows(ConflictException.class, () -> workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.PAYMENT_CONFIRMED, null, "no receipt")));

        mint.setProviderReceipt("RCPT-RECON");
        mint.setPaidAmountKes(new BigDecimal("500.00"));
        assertThrows(ConflictException.class, () -> workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.PAYMENT_CONFIRMED, null, "underpaid")));

        mint.setPaidAmountKes(new BigDecimal("1000000.00"));
        assertEquals(MintStatus.PAYMENT_CONFIRMED, workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.PAYMENT_CONFIRMED, null, "verified")).status());

        mint.setStatus(MintStatus.RECONCILIATION_REQUIRED);
        mint.setStatusBeforeReconciliation(MintStatus.MINT_SUBMITTED);
        mint.setMintTransactionId("0.0.555@1700000000.000000001");
        assertThrows(ConflictException.class, () -> workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.PAYMENT_PENDING, null, "not payment")));

        mint.setStatusBeforeReconciliation(MintStatus.PAYMENT_PENDING);
        assertThrows(ConflictException.class, () -> workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.PAYMENT_PENDING, null, "chain mint exists")));
        mint.setMintTransactionId(null);
        MintWorkflowResponse reopened = workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.PAYMENT_PENDING, null, "reopen window"));
        assertEquals(MintStatus.PAYMENT_PENDING, reopened.status());
        assertNotNull(mint.getPaymentExpiresAt());

        mint.setStatus(MintStatus.RECONCILIATION_REQUIRED);
        mint.setMintTransactionId("0.0.555@1700000000.000000001");
        mint.setTokensMinted(null);
        assertThrows(ConflictException.class, () -> workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.MINT_CONFIRMED, null, "missing tokens")));
        assertThrows(ConflictException.class, () -> workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.MINT_CONFIRMED, null, "wrong tokens",
                        new BigDecimal("999999.00000000"))));
        assertEquals(MintStatus.MINT_CONFIRMED, workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.MINT_CONFIRMED, null, "ledger verified",
                        new BigDecimal("1000000.00000000"))).status());
        assertEquals(0, mint.getTokensMinted().compareTo(mint.getTokensAmount()));
    }

    @Test
    void claimNextStepHardStopsApprovedMintWithoutApproverOrReceipt() {
        mint.setStatus(MintStatus.APPROVED);
        mint.setApproverId(null);
        mint.setApprovedAt(NOW);
        mint.setProviderReceipt("RCPT-1");
        assertThrows(ConflictException.class,
                () -> executionTransactions.claimNextStep(mintId, executorId, null, true));

        mint.setApproverId(approverId);
        mint.setApprovedAt(NOW);
        mint.setProviderReceipt(null);
        assertThrows(ConflictException.class,
                () -> executionTransactions.claimNextStep(mintId, executorId, null, true));
        assertTrue(attempts.isEmpty());
        assertEquals(MintStatus.APPROVED, mint.getStatus());
        verifyNoInteractions(adminMintService);
    }

    @Test
    void sdkConfirmationFailsClosedOnMissingStatusGenericIdOrMissingAmountAndLateSetsTokens() {
        mint.setStatus(MintStatus.APPROVED);
        mint.setApproverId(approverId);
        mint.setApprovedAt(NOW);
        mint.setProviderReceipt("RCPT-1");
        var claim = executionTransactions.claimNextStep(mintId, executorId, null, true);
        assertTrue(claim.shouldExecute());
        MintExecutionAttempt attempt = attempts.values().iterator().next();

        executionTransactions.recordHttpOutcome(attempt.getId(),
                "{\"transactionId\":\"0.0.555@1700000000.000000001\"}");
        assertEquals(MintStatus.MINT_SUBMITTED, mint.getStatus());
        assertNull(mint.getTokensMinted());
        assertNotEquals(ExecutionAttemptStatus.SUCCEEDED, attempt.getStatus());

        executionTransactions.recordHttpOutcome(attempt.getId(),
                "{\"status\":\"CONFIRMED\",\"id\":\"operation-uuid-only\"}");
        assertEquals(MintStatus.MINT_SUBMITTED, mint.getStatus());
        assertNull(mint.getTokensMinted());

        executionTransactions.recordHttpOutcome(attempt.getId(),
                "{\"status\":\"CONFIRMED\",\"transactionId\":\"0.0.555@1700000000.000000001\"}");
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, mint.getStatus());
        assertEquals("MINTED_AMOUNT_UNVERIFIED", mint.getFailureReason());
        assertNull(mint.getTokensMinted());
        assertEquals("0.0.555@1700000000.000000001", mint.getMintTransactionId());

        assertEquals(MintStatus.MINT_CONFIRMED, workflowService.reconcile(
                mintId, approverId, new ReconcileMintRequest(MintStatus.MINT_CONFIRMED, null,
                        "checked ledger", new BigDecimal("1000000.00000000"))).status());

        // Late confirmation on another mint in RECONCILIATION_REQUIRED also populates verified tokensMinted
        attempts.clear();
        mint.setTokensMinted(null);
        mint.setMintTransactionId(null);
        mint.setStatus(MintStatus.APPROVED);
        mint.setProviderReceipt("RCPT-2");
        var secondClaim = executionTransactions.claimNextStep(mintId, executorId, null, true);
        MintExecutionAttempt secondAttempt = attempts.values().iterator().next();
        executionTransactions.recordUnknownOutcome(secondAttempt.getId(), "simulated timeout");
        // Force reconciliation to simulate timeout escalation then late confirmation
        executionTransactions.recordHttpOutcome(secondAttempt.getId(),
                "{\"status\":\"CONFIRMED\",\"transactionId\":\"0.0.555@1700000000.000000009\",\"amount\":\"999999\"}");
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, mint.getStatus());
        executionTransactions.recordChainConfirmation(secondAttempt.getId(),
                "0.0.555@1700000000.000000009", new BigDecimal("1000000"), "{}");
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, mint.getStatus());
        assertEquals(0, mint.getTokensMinted().compareTo(mint.getTokensAmount()));
        assertEquals(ExecutionAttemptStatus.SUCCEEDED, secondAttempt.getStatus());
        assertNotNull(secondClaim.work());
    }

}
