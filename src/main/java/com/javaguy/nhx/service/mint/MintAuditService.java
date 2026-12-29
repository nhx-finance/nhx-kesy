package com.javaguy.nhx.service.mint;

import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.MintAuditEvent;
import com.javaguy.nhx.model.enums.MintStatus;
import com.javaguy.nhx.repository.MintAuditEventRepository;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class MintAuditService {

    private final MintAuditEventRepository auditEventRepository;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public MintAuditEvent record(Mint mint, MintStatus fromStatus, String eventType, UUID actorId,
                                 String actorType, UUID attemptId, String reason, Map<String, ?> metadata) {
        return record(mint, fromStatus, mint.getStatus(), eventType, actorId, actorType, attemptId, reason, metadata);
    }

    public MintAuditEvent record(Mint mint, MintStatus fromStatus, MintStatus toStatus, String eventType,
                                 UUID actorId, String actorType, UUID attemptId, String reason,
                                 Map<String, ?> metadata) {
        String metadataJson = null;
        if (metadata != null && !metadata.isEmpty()) {
            try {
                metadataJson = objectMapper.writeValueAsString(metadata);
            } catch (JacksonException e) {
                metadataJson = "{\"serializationError\":true}";
            }
        }
        return auditEventRepository.save(MintAuditEvent.builder()
                .id(UUID.randomUUID())
                .mint(mint)
                .fromStatus(fromStatus)
                .toStatus(toStatus != null ? toStatus : mint.getStatus())
                .eventType(eventType)
                .actorId(actorId)
                .actorType(actorType)
                .attemptId(attemptId)
                .reason(MintConventions.truncate(reason, 1000))
                .metadataJson(metadataJson)
                .traceId(MintConventions.truncate(MDC.get("traceId"), 64))
                .createdAt(Instant.now(clock))
                .build());
    }
}
