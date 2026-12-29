package com.javaguy.nhx.service.email.outbox;

import com.javaguy.nhx.metrics.FinancialMetrics;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.model.enums.OutboxStatus;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class NotificationOutboxRelayTest {

    @Test
    void processBatchContinuesAfterSingleDeliveryFailureAndRecordsMetrics() throws Exception {
        OutboxRelayTransactions transactions = mock(OutboxRelayTransactions.class);
        OutboxEmailSender sender = mock(OutboxEmailSender.class);
        FinancialMetrics metrics = mock(FinancialMetrics.class);

        NotificationOutbox bad = item(OutboxEventType.OTP_EMAIL);
        NotificationOutbox good = item(OutboxEventType.WELCOME_EMAIL);
        when(transactions.claimBatch()).thenReturn(List.of(bad, good));
        doThrow(new RuntimeException("smtp down")).when(sender).send(bad);
        when(transactions.markFailure(eq(bad.getId()), any())).thenReturn(OutboxStatus.PENDING);

        new NotificationOutboxRelay(transactions, sender, metrics).processBatch();

        verify(transactions).markSent(good.getId());
        verify(transactions, never()).markSent(bad.getId());
        verify(transactions).markFailure(eq(bad.getId()), eq(RuntimeException.class.getSimpleName()));
        verify(metrics).recordOutboxDelivery(OutboxStatus.SENT);
        verify(metrics).recordOutboxDelivery(OutboxStatus.PENDING);
        assertThat(bad.getRecipientEmail()).doesNotContain("smtp down");
    }

    private NotificationOutbox item(OutboxEventType type) {
        return NotificationOutbox.builder()
                .id(UUID.randomUUID())
                .eventType(type)
                .recipientEmail("user@example.com")
                .status(OutboxStatus.PROCESSING)
                .maxAttempts(8)
                .nextAttemptAt(Instant.now())
                .createdAt(Instant.now())
                .build();
    }
}
