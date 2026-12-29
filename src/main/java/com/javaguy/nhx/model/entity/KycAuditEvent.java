package com.javaguy.nhx.model.entity;

import com.javaguy.nhx.model.enums.KycStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;
import org.springframework.data.domain.Persistable;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "kyc_audit_events")
@Immutable
@Getter
@Builder
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
public class KycAuditEvent implements Persistable<UUID> {

    @Id
    private UUID id;

    @Column(name = "kyc_case_id", nullable = false, updatable = false)
    private UUID kycCaseId;

    @Column(name = "kyc_document_id", updatable = false)
    private UUID kycDocumentId;

    @Column(name = "actor_user_id", updatable = false)
    private UUID actorUserId;

    @Column(nullable = false, length = 64, updatable = false)
    private String action;

    @Enumerated(EnumType.STRING)
    @Column(name = "from_status", length = 40, updatable = false)
    private KycStatus fromStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "to_status", length = 40, updatable = false)
    private KycStatus toStatus;

    @Column(length = 500, updatable = false)
    private String reason;

    @Column(name = "trace_id", length = 64, updatable = false)
    private String traceId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Override
    @Transient
    public boolean isNew() {
        return true;
    }
}
