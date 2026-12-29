package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.exception.custom.SdkAmbiguousOutcomeException;
import com.javaguy.nhx.exception.custom.SdkDefinitiveRejectionException;
import com.javaguy.nhx.model.dto.response.MintWorkflowResponse;
import com.javaguy.nhx.model.enums.MintStep;
import com.javaguy.nhx.service.mint.MintExecutionTransactions.AttemptWork;
import com.javaguy.nhx.service.mint.MintExecutionTransactions.ClaimResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClientException;

import java.util.UUID;

/**
 * Orchestrates money-moving SDK calls strictly outside database transactions.
 * Stable idempotency keys and attempt rows are persisted and committed before any HTTP call.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class MintExecutionService {

    private final MintExecutionTransactions transactions;
    private final AdminMintService adminMintService;

    public MintWorkflowResponse execute(UUID mintId, UUID executorId, Long expectedVersion) {
        ClaimResult claim = transactions.claimNextStep(mintId, executorId, expectedVersion, true);
        if (!claim.shouldExecute()) {
            return claim.currentState();
        }

        AttemptWork work = claim.work();
        try {
            String responseBody = work.step() == MintStep.MINT
                    ? adminMintService.mint(work.amount(), work.idempotencyKey())
                    : adminMintService.transfer(work.amount(), work.destination(), work.idempotencyKey());
            return transactions.recordHttpOutcome(work.attemptId(), responseBody);
        } catch (SdkDefinitiveRejectionException e) {
            log.warn("SDK definitive rejection for mint {} key {}: HTTP {}",
                    mintId, work.idempotencyKey(), e.getStatusCode());
            return transactions.recordDefinitiveRejection(work.attemptId(), e.getStatusCode());
        } catch (SdkAmbiguousOutcomeException e) {
            log.warn("SDK ambiguous outcome for mint {} key {}: {}", mintId, work.idempotencyKey(), e.getMessage());
            return transactions.recordUnknownOutcome(work.attemptId(), e.getMessage());
        } catch (RestClientException e) {
            log.warn("SDK unexpected RestClient exception for mint {} key {}: {}",
                    mintId, work.idempotencyKey(), e.getClass().getSimpleName());
            return transactions.recordUnknownOutcome(work.attemptId(), "SDK_CLIENT_ERROR");
        }
    }
}
