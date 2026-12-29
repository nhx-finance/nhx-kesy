package com.javaguy.nhx.repository;

import com.javaguy.nhx.model.entity.MintAuditEvent;
import org.springframework.data.domain.Pageable;
import org.springframework.data.repository.Repository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MintAuditEventRepository extends Repository<MintAuditEvent, UUID> {
    MintAuditEvent save(MintAuditEvent event);

    List<MintAuditEvent> findByMintIdOrderByCreatedAtAsc(UUID mintId, Pageable pageable);

    Optional<MintAuditEvent> findTopByMintIdOrderByCreatedAtDescIdDesc(UUID mintId);

    long countByMintIdAndEventType(UUID mintId, String eventType);
}
