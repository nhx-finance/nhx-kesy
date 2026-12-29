package com.javaguy.nhx.model.dto.response;

import com.javaguy.nhx.model.entity.MintAuditEvent;
import com.javaguy.nhx.model.enums.MintStatus;

import java.time.Instant;
import java.util.UUID;

public record MintAuditEventResponse(
        UUID id,
        MintStatus fromStatus,
        MintStatus toStatus,
        String eventType,
        UUID actorId,
        String actorType,
        UUID attemptId,
        String reason,
        String metadataJson,
        String traceId,
        Instant createdAt) {

    public static MintAuditEventResponse from(MintAuditEvent event) {
        return new MintAuditEventResponse(
                event.getId(), event.getFromStatus(), event.getToStatus(), event.getEventType(),
                event.getActorId(), event.getActorType(), event.getAttemptId(), event.getReason(),
                event.getMetadataJson(), event.getTraceId(), event.getCreatedAt());
    }
}
