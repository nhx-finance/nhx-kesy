package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.config.properties.AppProperties;
import com.javaguy.nhx.exception.custom.AccountDisabledException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.model.dto.request.KycSubmissionRequest;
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
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class KycSubmissionPersistence {

    private final EntityManager entityManager;
    private final KycCaseRepository kycCaseRepository;
    private final KycDocumentRepository kycDocumentRepository;
    private final KycAuditEventRepository kycAuditEventRepository;
    private final NotificationOutboxService notificationOutboxService;
    private final Clock clock;
    private final AppProperties appProperties;

    @Transactional
    public KycDocument persistSubmission(UUID userId, UUID preGeneratedCaseId, UUID submissionId,
                                         KycSubmissionRequest request, String canonicalDocumentType,
                                         ValidatedKycFiles files, String frontKey, String backKey) {
        User user = entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
        if (user == null) {
            throw new ResourceNotFoundException("User not found");
        }
        if (!user.isEnabled()) {
            throw new AccountDisabledException("Account is disabled");
        }
        if (user.getKycStatus() == KycStatus.VERIFIED) {
            throw new ConflictException("KYC has already been verified");
        }

        KycCase kc = kycCaseRepository.findByIdForUpdate(preGeneratedCaseId).orElse(null);
        if (kc == null) {
            kc = kycCaseRepository.findByUserIdForUpdate(userId).orElse(null);
        }

        Instant now = Instant.now(clock);
        KycStatus fromStatus;
        if (kc == null) {
            kc = KycCase.builder()
                    .id(preGeneratedCaseId)
                    .user(user)
                    .status(KycStatus.UNVERIFIED)
                    .createdAt(now)
                    .updatedAt(now)
                    .initiatedAt(now)
                    .build();
            entityManager.persist(kc);
            fromStatus = user.getKycStatus() != null ? user.getKycStatus() : KycStatus.UNVERIFIED;
            ensureCaseStatusAllowsSubmission(fromStatus);
        } else {
            fromStatus = kc.getStatus();
            ensureCaseStatusAllowsSubmission(kc.getStatus());
            if (user.getKycStatus() == KycStatus.SUBMITTED && kc.getStatus() != KycStatus.SUBMITTED) {
                throw new ConflictException("KYC submission is already under review");
            }
        }

        KycDocument priorCurrent = kycDocumentRepository.findCurrentByCaseId(kc.getId()).orElse(null);
        if (priorCurrent != null) {
            priorCurrent.setCurrent(false);
            if (priorCurrent.getStatus() != KycStatus.VERIFIED) {
                priorCurrent.setStatus(KycStatus.SUPERSEDED);
            }
            entityManager.flush();
        }

        long existingCount = kycDocumentRepository.countByKycCaseId(kc.getId());
        KycDocument doc = KycDocument.builder()
                .id(submissionId)
                .kycCase(kc)
                .user(user)
                .fullName(request.getFullName().trim())
                .dob(request.getDob().toString())
                .documentType(canonicalDocumentType)
                .documentNumber(request.getDocumentNumber().trim())
                .documentFrontPath(frontKey)
                .documentBackPath(backKey)
                .documentFrontContentType(files.frontContentType())
                .documentBackContentType(files.backContentType())
                .documentFrontSha256(files.frontSha256())
                .documentBackSha256(files.backSha256())
                .documentFrontSize((long) files.frontBytes().length)
                .documentBackSize(files.backBytes() != null ? (long) files.backBytes().length : null)
                .submissionNumber((int) existingCount + 1)
                .status(KycStatus.SUBMITTED)
                .current(true)
                .submittedAt(now)
                .build();
        entityManager.persist(doc);

        kc.setCurrentDocumentId(doc.getId());
        kc.setStatus(KycStatus.SUBMITTED);
        if (kc.getInitiatedAt() == null) {
            kc.setInitiatedAt(now);
        }
        kc.setUpdatedAt(now);

        user.setKycStatus(KycStatus.SUBMITTED);
        entityManager.flush();

        KycAuditSupport.record(kycAuditEventRepository, clock, kc.getId(), doc.getId(), userId,
                "SUBMISSION_CREATED", fromStatus, KycStatus.SUBMITTED, null);

        Map<String, Object> adminVars = new HashMap<>();
        adminVars.put("caseId", kc.getId().toString());
        adminVars.put("userId", user.getId().toString());
        adminVars.put("userName", buildDisplayName(user, request.getFullName()));
        adminVars.put("submittedAt", now.toString());
        adminVars.put("adminPortalUrl", appProperties.baseUrl() + "/admin/kyc");
        notificationOutboxService.enqueueForAdmin(OutboxEventType.KYC_SUBMITTED_ADMIN, adminVars,
                "kyc-admin-submitted:" + doc.getId());

        Map<String, Object> userVars = new HashMap<>();
        userVars.put("status", KycStatus.SUBMITTED.name());
        userVars.put("firstName", user.getFirstName() != null ? user.getFirstName() : "there");
        notificationOutboxService.enqueueForUser(user, OutboxEventType.KYC_SUBMITTED_USER, userVars,
                "kyc-user-submitted:" + doc.getId());

        return doc;
    }

    private void ensureCaseStatusAllowsSubmission(KycStatus status) {
        KycStatus effective = status == null ? KycStatus.UNVERIFIED : status;
        switch (effective) {
            case UNVERIFIED, PENDING, INITIATED, RESUBMISSIONREQUIRED -> {
            }
            case VERIFIED -> throw new ConflictException("KYC has already been verified");
            case SUBMITTED -> throw new ConflictException("KYC submission is already under review");
            case REJECTED -> throw new ConflictException(
                    "KYC was rejected. Re-initiate KYC before submitting new documents");
            default -> throw new ConflictException("KYC case cannot accept a submission in its current state");
        }
    }

    private String buildDisplayName(User user, String fallbackFullName) {
        String first = user.getFirstName();
        String last = user.getLastName();
        if (first != null && !first.isBlank()) {
            return last != null && !last.isBlank() ? first + " " + last : first;
        }
        return fallbackFullName != null ? fallbackFullName.trim() : "Applicant";
    }
}
