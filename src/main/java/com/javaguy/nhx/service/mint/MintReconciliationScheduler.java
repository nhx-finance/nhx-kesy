package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.config.properties.SdkProperties;
import com.javaguy.nhx.service.mint.MintExecutionTransactions.AttemptWork;
import com.javaguy.nhx.service.mint.MintExecutionTransactions.DueAttempt;
import com.javaguy.nhx.model.enums.MintStep;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.List;

@Component
@ConditionalOnProperty(prefix = "app.mint", name = "reconciliation-enabled", havingValue = "true", matchIfMissing = false)
@RequiredArgsConstructor
@Slf4j
public class MintReconciliationScheduler {

    private static final int BATCH_LIMIT = 50;

    private final AdminMintService adminMintService;
    private final MintExecutionTransactions executionTransactions;
    private final PaymentConfirmationService paymentConfirmationService;
    private final SdkProperties sdkProperties;

    @Scheduled(fixedDelayString = "${app.mint.reconciliation-interval:30s}")
    public void reconcile() {
        try {
            reconcileBatch();
        } catch (Exception e) {
            log.error("Mint reconciliation batch failed: {}", e.getClass().getSimpleName(), e);
        }
    }

    public void reconcileBatch() {
        List<DueAttempt> due = executionTransactions.getDueAttemptSnapshots(BATCH_LIMIT);
        for (DueAttempt item : due) {
            processAttempt(item);
        }

        for (java.util.UUID expiredMintId : paymentConfirmationService.findExpiredPaymentPendingIds(BATCH_LIMIT)) {
            try {
                paymentConfirmationService.expirePaymentIfDue(expiredMintId);
            } catch (Exception e) {
                log.warn("Payment expiry processing failed for mint {}: {}", expiredMintId, e.getClass().getSimpleName());
            }
        }
    }

    private void processAttempt(DueAttempt item) {
        SdkOperationStatus status;
        try {
            status = adminMintService.getOperationStatus(item.idempotencyKey());
        } catch (RuntimeException e) {
            executionTransactions.recordPollWithoutProgress(item.attemptId(), true, true);
            return;
        }

        try {
            if (status == null) {
                executionTransactions.recordPollWithoutProgress(item.attemptId(), true, true);
                return;
            }
            if (status.notFound()) {
                if (sdkProperties.idempotencyGuaranteed()) {
                    AttemptWork retry = executionTransactions.prepareSafeRetry(item.attemptId());
                    if (retry != null) {
                        executeHttpRetry(retry);
                    } else {
                        executionTransactions.recordPollWithoutProgress(item.attemptId(), true, true);
                    }
                } else {
                    executionTransactions.recordPollWithoutProgress(item.attemptId(), true, true);
                }
                return;
            }
            if (status.isConfirmed()) {
                if (status.transactionId() != null && !status.transactionId().isBlank()) {
                    executionTransactions.recordChainConfirmation(item.attemptId(), status.transactionId(),
                            status.amount(), status.rawBody());
                } else {
                    executionTransactions.recordPollWithoutProgress(item.attemptId(), true, true);
                }
                return;
            }
            if (status.isPending()) {
                executionTransactions.recordPollWithoutProgress(item.attemptId(), false, true,
                        "EXECUTION_PENDING_TIMEOUT");
                return;
            }
            if (status.isFailed()) {
                executionTransactions.recordDownstreamFailure(item.attemptId(), status.status());
                return;
            }
            executionTransactions.recordPollWithoutProgress(item.attemptId(), true, true);
        } catch (Exception e) {
            log.warn("Error processing reconciliation state for attempt {}: {}",
                    item.attemptId(), e.getClass().getSimpleName());
        }
    }

    private void executeHttpRetry(AttemptWork work) {
        try {
            String body = work.step() == MintStep.MINT
                    ? adminMintService.mint(work.amount(), work.idempotencyKey())
                    : adminMintService.transfer(work.amount(), work.destination(), work.idempotencyKey());
            executionTransactions.recordHttpOutcome(work.attemptId(), body);
        } catch (com.javaguy.nhx.exception.custom.SdkDefinitiveRejectionException e) {
            executionTransactions.recordDefinitiveRejection(work.attemptId(), e.getStatusCode());
        } catch (com.javaguy.nhx.exception.custom.SdkAmbiguousOutcomeException e) {
            executionTransactions.recordUnknownOutcome(work.attemptId(), e.getMessage());
        }
    }
}
