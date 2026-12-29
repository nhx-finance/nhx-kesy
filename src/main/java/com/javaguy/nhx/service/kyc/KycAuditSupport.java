package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.model.entity.KycAuditEvent;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.repository.KycAuditEventRepository;
import org.slf4j.MDC;

import java.time.Clock;
import java.time.Instant;
import java.util.UUID;

final class KycAuditSupport {

    private KycAuditSupport() {
    }

    static void record(KycAuditEventRepository repository, Clock clock, UUID caseId, UUID documentId,
                       UUID actorUserId, String action, KycStatus fromStatus, KycStatus toStatus, String reason) {
        String safeReason = reason != null && reason.length() > 500 ? reason.substring(0, 500) : reason;
        String traceId = MDC.get("traceId");
        if (traceId != null && traceId.length() > 64) {
            traceId = traceId.substring(0, 64);
        }
        repository.save(KycAuditEvent.builder()
                .id(UUID.randomUUID())
                .kycCaseId(caseId)
                .kycDocumentId(documentId)
                .actorUserId(actorUserId)
                .action(action)
                .fromStatus(fromStatus)
                .toStatus(toStatus)
                .reason(safeReason)
                .traceId(traceId)
                .createdAt(Instant.now(clock))
                .build());
    }
}
