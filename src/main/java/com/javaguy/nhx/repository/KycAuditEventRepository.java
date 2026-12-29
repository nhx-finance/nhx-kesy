package com.javaguy.nhx.repository;

import com.javaguy.nhx.model.entity.KycAuditEvent;
import org.springframework.data.repository.Repository;

import java.util.List;
import java.util.UUID;

public interface KycAuditEventRepository extends Repository<KycAuditEvent, UUID> {
    KycAuditEvent save(KycAuditEvent event);
    List<KycAuditEvent> findByKycCaseIdOrderByCreatedAtAsc(UUID kycCaseId);
}
