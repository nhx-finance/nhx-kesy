package com.javaguy.nhx.model.entity;

import com.javaguy.nhx.model.enums.MintStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Immutable;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "mint_audit_events")
@Immutable
@Getter
@Builder
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@AllArgsConstructor
public class MintAuditEvent {

    @Id
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "mint_id", nullable = false, updatable = false)
    private Mint mint;

    @Enumerated(EnumType.STRING)
    @Column(name = "from_status", length = 40, updatable = false)
    private MintStatus fromStatus;

    @Enumerated(EnumType.STRING)
    @Column(name = "to_status", length = 40, nullable = false, updatable = false)
    private MintStatus toStatus;

    @Column(name = "event_type", length = 64, nullable = false, updatable = false)
    private String eventType;

    @Column(name = "actor_id", updatable = false)
    private UUID actorId;

    @Column(name = "actor_type", length = 24, nullable = false, updatable = false)
    private String actorType;

    @Column(name = "attempt_id", updatable = false)
    private UUID attemptId;

    @Column(length = 1000, updatable = false)
    private String reason;

    @Column(name = "metadata_json", columnDefinition = "TEXT", updatable = false)
    private String metadataJson;

    @Column(name = "trace_id", length = 64, updatable = false)
    private String traceId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;
}
