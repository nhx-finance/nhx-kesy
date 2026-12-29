package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.InvalidMintStatusTransitionException;
import com.javaguy.nhx.model.dto.request.ConfirmMintPaymentRequest;
import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.entity.Wallet;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.repository.MintRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class PaymentConfirmationServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");

    @Mock private MintRepository mintRepository;
    @Mock private MintAuditService auditService;
    @Mock private NotificationOutboxService outboxService;

    private PaymentConfirmationService service;
    private Mint mint;
    private UUID adminId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        service = new PaymentConfirmationService(mintRepository, new MintStateMachine(),
                auditService, outboxService, Clock.fixed(NOW, ZoneOffset.UTC));
        UUID mintId = UUID.randomUUID();
        User user = User.builder().id(UUID.randomUUID()).email("u@test.com").build();
        Wallet wallet = Wallet.builder().id(UUID.randomUUID()).user(user).walletAddress("0.0.12345").build();
        mint = Mint.builder().id(mintId).user(user).wallet(wallet)
                .amountKes(new BigDecimal("1000000.00")).tokensAmount(new BigDecimal("1000000.00000000"))
                .status(MintStatus.PAYMENT_PENDING).paymentReference("KESY-TESTREF00000001")
                .createdAt(NOW).build();
        when(mintRepository.findByIdForUpdate(mintId)).thenReturn(Optional.of(mint));
    }

    private ConfirmMintPaymentRequest validRequest() {
        return new ConfirmMintPaymentRequest("KESY-TESTREF00000001", "RCPT-001",
                new BigDecimal("1000000.00"), null);
    }

    @Test
    void exactMatchConfirmsOnceAndReplayIsIdempotentWithoutDuplicateAuditOrOutbox() {
        Mint confirmed = service.confirmPayment(mint.getId(), adminId, validRequest());
        assertEquals(MintStatus.PAYMENT_CONFIRMED, confirmed.getStatus());
        assertEquals("RCPT-001", confirmed.getProviderReceipt());
        assertEquals(adminId, confirmed.getPaymentConfirmedBy());
        assertEquals(NOW, confirmed.getPaidAt());
        assertEquals("MANUAL_VERIFIED", confirmed.getPaymentProvider());

        Mint replay = service.confirmPayment(mint.getId(), adminId, validRequest());
        assertEquals(MintStatus.PAYMENT_CONFIRMED, replay.getStatus());

        verify(auditService, times(1)).record(eq(mint), eq(MintStatus.PAYMENT_PENDING),
                eq("PAYMENT_CONFIRMED"), eq(adminId), eq("ADMIN"), isNull(), isNull(), anyMap());
        verify(outboxService, times(1)).enqueueForUser(eq(mint.getUser()),
                eq(OutboxEventType.MINT_STATUS_CHANGED), anyMap(), eq("mint-payment-confirmed:" + mint.getId()));
    }

    @Test
    void paymentConfirmedWithDifferentReceiptThrows409() {
        mint.setStatus(MintStatus.PAYMENT_CONFIRMED);
        mint.setProviderReceipt("RCPT-ORIGINAL");
        assertThrows(ConflictException.class, () -> service.confirmPayment(mint.getId(), adminId, validRequest()));
        assertEquals("RCPT-ORIGINAL", mint.getProviderReceipt());
    }

    @Test
    void amountMismatchFlagsReconciliationNeverConfirmsOrCredits() {
        var badAmount = new ConfirmMintPaymentRequest("KESY-TESTREF00000001", "RCPT-002",
                new BigDecimal("999999.99"), null);
        Mint result = service.confirmPayment(mint.getId(), adminId, badAmount);

        assertEquals(MintStatus.RECONCILIATION_REQUIRED, result.getStatus());
        assertEquals(MintStatus.PAYMENT_PENDING, result.getStatusBeforeReconciliation());
        assertEquals("PAYMENT_AMOUNT_MISMATCH", result.getFailureReason());
        assertNull(result.getProviderReceipt());
        verify(outboxService, never()).enqueueForUser(any(), any(), anyMap(), anyString());
    }

    @Test
    void referenceMismatchFlagsReconciliation() {
        var badRef = new ConfirmMintPaymentRequest("KESY-WRONGREF", "RCPT-003",
                new BigDecimal("1000000.00"), null);
        Mint result = service.confirmPayment(mint.getId(), adminId, badRef);
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, result.getStatus());
        assertEquals("PAYMENT_REFERENCE_MISMATCH", result.getFailureReason());
        assertNull(result.getProviderReceipt());
    }

    @Test
    void scaleOverflowPaidAmountNeverCredits() {
        var badScale = new ConfirmMintPaymentRequest("KESY-TESTREF00000001", "RCPT-004",
                new BigDecimal("1000000.001"), null);
        Mint result = service.confirmPayment(mint.getId(), adminId, badScale);
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, result.getStatus());
        assertNull(result.getPaidAmountKes());
        assertNull(result.getProviderReceipt());
    }

    @Test
    void duplicateReceiptOnAnotherMintFlagsThisMintAndNeverSetsProviderReceiptOnLoser() {
        Mint other = Mint.builder().id(UUID.randomUUID()).status(MintStatus.PAYMENT_CONFIRMED)
                .providerReceipt("RCPT-001").build();
        when(mintRepository.findByProviderReceipt("RCPT-001")).thenReturn(Optional.of(other));

        Mint result = service.confirmPayment(mint.getId(), adminId, validRequest());
        assertEquals(MintStatus.RECONCILIATION_REQUIRED, result.getStatus());
        assertEquals("DUPLICATE_PROVIDER_RECEIPT", result.getFailureReason());
        assertNull(result.getProviderReceipt(), "losing mint must never store the duplicate receipt");
        verify(auditService).record(eq(mint), eq(MintStatus.PAYMENT_PENDING),
                eq("PAYMENT_DUPLICATE_RECEIPT"), eq(adminId), eq("ADMIN"), isNull(),
                eq("DUPLICATE_PROVIDER_RECEIPT"), anyMap());
    }

    @Test
    void cannotConfirmPaymentFromRequestedApprovedOrRejectedStatuses() {
        for (MintStatus status : new MintStatus[]{MintStatus.REQUESTED, MintStatus.APPROVED, MintStatus.REJECTED}) {
            Mint m = Mint.builder().id(mint.getId()).status(status)
                    .paymentReference("KESY-TESTREF00000001").amountKes(mint.getAmountKes()).build();
            when(mintRepository.findByIdForUpdate(mint.getId())).thenReturn(Optional.of(m));
            var ex = assertThrows(com.javaguy.nhx.exception.custom.BaseException.class,
                    () -> service.confirmPayment(mint.getId(), adminId, validRequest()));
            assertEquals(409, ex.getStatus().value());
            assertEquals(status, m.getStatus());
        }
    }

    @Test
    void providerConfirmationUsesProviderActorTypeAndMpesaProvider() {
        Mint result = service.confirmProviderPaymentById(mint.getId(), new ConfirmMintPaymentRequest(
                mint.getPaymentReference(), "RCPT-WEBHOOK", new BigDecimal("1000000.00"), null));
        assertEquals(MintStatus.PAYMENT_CONFIRMED, result.getStatus());
        assertEquals("MPESA", result.getPaymentProvider());
        verify(auditService).record(eq(mint), eq(MintStatus.PAYMENT_PENDING), eq("PAYMENT_CONFIRMED"),
                isNull(), eq("PAYMENT_PROVIDER"), isNull(), isNull(), argThat((Map<String, ?> m) ->
                        "RCPT-WEBHOOK".equals(m.get("providerReceipt"))));
    }


    @Test
    void webhookByIdRequiresPaymentReferenceAndConflictingReplayPayloadRejected() {
        ConfirmMintPaymentRequest missingRef = new ConfirmMintPaymentRequest(
                null, "RCPT-9", new BigDecimal("1000000.00"), null);
        assertThrows(com.javaguy.nhx.exception.custom.BadRequestException.class,
                () -> service.confirmProviderPaymentById(mint.getId(), missingRef));
        assertEquals(MintStatus.PAYMENT_PENDING, mint.getStatus());

        service.confirmPayment(mint.getId(), adminId, validRequest());
        ConfirmMintPaymentRequest conflictingReplay = new ConfirmMintPaymentRequest(
                mint.getPaymentReference(), "RCPT-001", new BigDecimal("1000001.00"), null);
        assertThrows(ConflictException.class,
                () -> service.confirmProviderPaymentById(mint.getId(), conflictingReplay));
        assertEquals(0, mint.getPaidAmountKes().compareTo(new BigDecimal("1000000.00")));
    }


    @Test
    void overlongPaymentReferenceRejected() {
        String longRef = "R".repeat(101);
        assertThrows(com.javaguy.nhx.exception.custom.BadRequestException.class, () ->
                service.confirmPayment(mint.getId(), adminId,
                        new ConfirmMintPaymentRequest(longRef, "RCPT-X", new BigDecimal("1000000.00"), null)));
        assertEquals(MintStatus.PAYMENT_PENDING, mint.getStatus());
    }
}
