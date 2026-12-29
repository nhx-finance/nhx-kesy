package com.javaguy.nhx.model.entity;

import com.javaguy.nhx.model.enums.KycStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "kyc_documents")
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class KycDocument {

    @Id
    private UUID id;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "kyc_case_id", nullable = false)
    private KycCase kycCase;

    @Column(name = "full_name", nullable = false)
    private String fullName;

    @Column(name = "dob", nullable = false)
    private String dob;

    @Column(name = "document_type", nullable = false)
    private String documentType;

    @Column(name = "document_number", nullable = false)
    private String documentNumber;

    @Column(name = "document_front_path")
    private String documentFrontPath;
    @Column(name = "document_back_path")
    private String documentBackPath;

    @Column(name = "document_front_content_type", length = 64)
    private String documentFrontContentType;

    @Column(name = "document_back_content_type", length = 64)
    private String documentBackContentType;

    @Column(name = "document_front_sha256", length = 64)
    private String documentFrontSha256;

    @Column(name = "document_back_sha256", length = 64)
    private String documentBackSha256;

    @Column(name = "document_front_size")
    private Long documentFrontSize;

    @Column(name = "document_back_size")
    private Long documentBackSize;

    @Column(name = "submission_number", nullable = false)
    private int submissionNumber;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 40)
    private KycStatus status;

    @Builder.Default
    @Column(name = "is_current", nullable = false)
    private boolean current = false;

    @Column(name = "reviewer_id")
    private UUID reviewerId;

    @Column(name = "reviewed_at")
    private Instant reviewedAt;

    @Column(name = "customer_message", length = 2000)
    private String customerMessage;

    @Column(name = "internal_notes", length = 4000)
    private String internalNotes;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "submitted_at", nullable = false)
    private Instant submittedAt;
}
