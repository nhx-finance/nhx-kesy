package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ForbiddenException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.model.dto.request.UpdateKycStatusRequest;
import com.javaguy.nhx.model.dto.response.KycCaseAdminResponse;
import com.javaguy.nhx.model.dto.response.KycReviewResponse;
import com.javaguy.nhx.model.entity.KycCase;
import com.javaguy.nhx.model.entity.KycDocument;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.repository.KycAuditEventRepository;
import com.javaguy.nhx.repository.KycCaseRepository;
import com.javaguy.nhx.repository.KycDocumentRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class KycReviewService {

    private static final Set<KycStatus> DECISION_TARGETS = Set.of(
            KycStatus.VERIFIED, KycStatus.REJECTED, KycStatus.RESUBMISSIONREQUIRED);

    private final EntityManager entityManager;
    private final KycCaseRepository kycCaseRepository;
    private final KycDocumentRepository kycDocumentRepository;
    private final KycAuditEventRepository kycAuditEventRepository;
    private final NotificationOutboxService notificationOutboxService;
    private final Clock clock;

    @Transactional(readOnly = true)
    public Page<KycCaseAdminResponse> listCases(KycStatus status, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "submittedAt"));
        Page<KycDocument> docs = status != null
                ? kycDocumentRepository.findCurrentByCaseStatus(status, pageable)
                : kycDocumentRepository.findAllCurrent(pageable);
        return docs.map(this::toAdminListItem);
    }

    @Transactional
    public KycReviewResponse reviewDecision(UUID targetId, UpdateKycStatusRequest request, UUID reviewerId) {
        if (reviewerId == null) {
            throw new ForbiddenException("Reviewer identity is required");
        }
        if (request == null || request.getStatus() == null) {
            throw new BadRequestException("status is required");
        }

        TargetLookup lookup = locateTarget(targetId);
        UUID caseId = lookup.caseId();
        UUID userId = lookup.userId();

        User user = entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
        if (user == null) {
            throw new ResourceNotFoundException("User not found");
        }
        KycCase kc = kycCaseRepository.findByIdForUpdate(caseId)
                .orElseThrow(() -> new ResourceNotFoundException("KYC case not found"));
        KycDocument targetDoc = kycDocumentRepository.findById(lookup.documentId())
                .orElseThrow(() -> new ResourceNotFoundException("KYC submission not found"));

        if (reviewerId.equals(user.getId())) {
            throw new ForbiddenException("Reviewers cannot review their own KYC submission");
        }
        if (kc.getCurrentDocumentId() == null || !kc.getCurrentDocumentId().equals(targetDoc.getId())) {
            throw new ConflictException("Submission is no longer the active KYC submission");
        }
        if (request.getExpectedVersion() != null
                && request.getExpectedVersion().longValue() != kc.getVersion()) {
            throw new ConflictException("KYC case version is stale; reload and retry");
        }

        KycStatus target = request.getStatus();
        if (!DECISION_TARGETS.contains(target)) {
            throw new BadRequestException("Decision status must be VERIFIED, REJECTED, or RESUBMISSIONREQUIRED");
        }
        if (kc.getStatus() != KycStatus.SUBMITTED || targetDoc.getStatus() != KycStatus.SUBMITTED) {
            throw new ConflictException("Only an active submitted KYC case can receive a review decision");
        }

        String customerReason = null;
        if (target == KycStatus.REJECTED || target == KycStatus.RESUBMISSIONREQUIRED) {
            if (request.getRejectionReason() == null || request.getRejectionReason().isBlank()) {
                throw new BadRequestException("rejectionReason is required for rejection or resubmission decisions");
            }
            if (request.getRejectionReason().length() > 2000) {
                throw new BadRequestException("rejectionReason must be at most 2000 characters");
            }
            customerReason = request.getRejectionReason().trim();
        }
        if (request.getReviewerNotes() != null && request.getReviewerNotes().length() > 4000) {
            throw new BadRequestException("reviewerNotes must be at most 4000 characters");
        }

        Instant now = Instant.now(clock);
        KycStatus fromStatus = kc.getStatus();

        kc.setStatus(target);
        kc.setReviewerId(reviewerId);
        kc.setReviewedAt(now);
        kc.setUpdatedAt(now);

        targetDoc.setStatus(target);
        targetDoc.setReviewerId(reviewerId);
        targetDoc.setReviewedAt(now);
        targetDoc.setCustomerMessage(customerReason);
        targetDoc.setInternalNotes(request.getReviewerNotes() != null && !request.getReviewerNotes().isBlank()
                ? request.getReviewerNotes().trim() : null);

        user.setKycStatus(target);

        KycAuditSupport.record(kycAuditEventRepository, clock, kc.getId(), targetDoc.getId(), reviewerId,
                "STATUS_CHANGED", fromStatus, target, customerReason);

        Map<String, Object> vars = new HashMap<>();
        vars.put("status", target.name());
        vars.put("firstName", user.getFirstName() != null ? user.getFirstName() : "there");
        if (customerReason != null) {
            vars.put("notes", customerReason);
        }
        notificationOutboxService.enqueueForUser(user, OutboxEventType.KYC_STATUS_CHANGED, vars,
                "kyc-status:" + kc.getId() + ":" + target.name() + ":" + targetDoc.getId());

        entityManager.flush();

        return KycReviewResponse.builder()
                .caseId(kc.getId())
                .submissionId(targetDoc.getId())
                .status(target)
                .version(kc.getVersion())
                .reviewedAt(now)
                .build();
    }

    private TargetLookup locateTarget(UUID targetId) {
        KycDocument directDoc = kycDocumentRepository.findById(targetId).orElse(null);
        if (directDoc != null) {
            UUID caseId = directDoc.getKycCase().getId();
            return new TargetLookup(caseId, directDoc.getUser().getId(), directDoc.getId());
        }
        KycCase byCase = kycCaseRepository.findById(targetId)
                .orElseThrow(() -> new ResourceNotFoundException("KYC submission not found"));
        if (byCase.getCurrentDocumentId() == null) {
            throw new ResourceNotFoundException("KYC submission not found");
        }
        UUID userId = byCase.getUser().getId();
        return new TargetLookup(byCase.getId(), userId, byCase.getCurrentDocumentId());
    }

    private KycCaseAdminResponse toAdminListItem(KycDocument doc) {
        KycCase kc = doc.getKycCase();
        return KycCaseAdminResponse.builder()
                .caseId(kc.getId())
                .currentSubmissionId(doc.getId())
                .userId(doc.getUser().getId())
                .fullName(doc.getFullName())
                .documentType(doc.getDocumentType())
                .documentNumberMasked(maskDocumentNumber(doc.getDocumentNumber()))
                .status(kc.getStatus())
                .submissionStatus(doc.getStatus())
                .version(kc.getVersion())
                .reviewerId(doc.getReviewerId())
                .reviewedAt(doc.getReviewedAt())
                .submittedAt(doc.getSubmittedAt())
                .build();
    }

    private String maskDocumentNumber(String documentNumber) {
        if (documentNumber == null || documentNumber.length() < 4) {
            return "****";
        }
        return "****" + documentNumber.substring(documentNumber.length() - 4);
    }

    private record TargetLookup(UUID caseId, UUID userId, UUID documentId) {
    }
}
