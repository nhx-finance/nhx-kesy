package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.exception.custom.AccountDisabledException;
import com.javaguy.nhx.exception.custom.BaseException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ResourceNotFoundException;
import com.javaguy.nhx.exception.custom.StorageException;
import com.javaguy.nhx.exception.custom.ValidationException;
import com.javaguy.nhx.model.dto.request.KycSubmissionRequest;
import com.javaguy.nhx.model.dto.response.KycStatusResponse;
import com.javaguy.nhx.model.dto.response.KycSubmissionResponse;
import com.javaguy.nhx.model.entity.KycCase;
import com.javaguy.nhx.model.entity.KycDocument;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.repository.KycAuditEventRepository;
import com.javaguy.nhx.repository.KycCaseRepository;
import com.javaguy.nhx.repository.KycDocumentRepository;
import com.javaguy.nhx.repository.UserRepository;
import com.javaguy.nhx.service.storage.DocumentStorageService;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import java.io.ByteArrayInputStream;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.Period;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Slf4j
public class KycService {

    private static final String SUBMIT_MESSAGE =
            "KYC documents submitted successfully. Your submission is under review.";
    private static final String INITIATE_MESSAGE =
            "KYC initiated. Proceed with document submission.";

    private final UserRepository userRepository;
    private final KycCaseRepository kycCaseRepository;
    private final KycDocumentRepository kycDocumentRepository;
    private final KycAuditEventRepository kycAuditEventRepository;
    private final EntityManager entityManager;
    private final KycSubmissionPersistence submissionPersistence;
    private final DocumentStorageService storageService;
    private final KycDocumentValidator documentValidator;
    private final Clock clock;
    private final KycStorageCleanupService storageCleanupService;

    @Transactional
    public Map<String, String> initiateKyc(UUID userId) {
        User user = lockUser(userId);
        if (!user.isEnabled()) {
            throw new AccountDisabledException("Account is disabled");
        }

        KycCase kc = kycCaseRepository.findByUserId(userId).orElse(null);
        KycStatus caseStatus = kc != null && kc.getStatus() != null
                ? kc.getStatus()
                : (user.getKycStatus() != null ? user.getKycStatus() : KycStatus.UNVERIFIED);

        if (user.getKycStatus() == KycStatus.VERIFIED || caseStatus == KycStatus.VERIFIED) {
            throw new ConflictException("KYC has already been verified");
        }
        if (caseStatus == KycStatus.SUBMITTED) {
            return Map.of(
                    "kycId", kc != null ? kc.getId().toString() : userId.toString(),
                    "status", KycStatus.SUBMITTED.name(),
                    "message", "KYC submission is already under review"
            );
        }
        if (kc != null && caseStatus == KycStatus.INITIATED) {
            return Map.of(
                    "kycId", kc.getId().toString(),
                    "status", KycStatus.INITIATED.name(),
                    "message", INITIATE_MESSAGE
            );
        }

        Instant now = Instant.now(clock);
        KycStatus fromStatus = kc != null && kc.getStatus() != null
                ? kc.getStatus()
                : (user.getKycStatus() != null ? user.getKycStatus() : KycStatus.UNVERIFIED);
        boolean isNew = kc == null;
        if (isNew) {
            kc = KycCase.builder()
                    .id(UUID.randomUUID())
                    .user(user)
                    .createdAt(now)
                    .build();
            entityManager.persist(kc);
        }

        kc.setStatus(KycStatus.INITIATED);
        if (kc.getInitiatedAt() == null) {
            kc.setInitiatedAt(now);
        }
        kc.setUpdatedAt(now);
        user.setKycStatus(KycStatus.INITIATED);
        userRepository.save(user);

        KycAuditSupport.record(kycAuditEventRepository, clock, kc.getId(), null, userId,
                "CASE_INITIATED", fromStatus, KycStatus.INITIATED, null);

        log.info("KYC initiated for user {} case {}", userId, kc.getId());
        return Map.of(
                "kycId", kc.getId().toString(),
                "status", KycStatus.INITIATED.name(),
                "message", INITIATE_MESSAGE
        );
    }

    /**
     * Orchestrates KYC submission outside a single long database transaction so blob uploads never hold
     * database connections or row locks. Blobs are uploaded first and compensated (deleted) if the
     * short atomic persistence transaction or a partial upload fails.
     */
    public KycSubmissionResponse submitDocuments(
            UUID userId,
            KycSubmissionRequest request,
            MultipartFile documentFront,
            MultipartFile documentBack) {

        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));
        if (!user.isEnabled()) {
            throw new AccountDisabledException("Account is disabled");
        }
        if (user.getKycStatus() == KycStatus.VERIFIED) {
            throw new ConflictException("KYC has already been verified");
        }

        KycCase caseSnapshot = kycCaseRepository.findByUserId(userId).orElse(null);
        KycStatus preStatus = caseSnapshot != null && caseSnapshot.getStatus() != null
                ? caseSnapshot.getStatus()
                : (user.getKycStatus() != null ? user.getKycStatus() : KycStatus.UNVERIFIED);
        assertSubmissionAllowed(preStatus);

        String canonicalDocumentType = validateSubmissionMetadata(request);
        ValidatedKycFiles files = documentValidator.validate(canonicalDocumentType, documentFront, documentBack);

        UUID caseId = caseSnapshot != null ? caseSnapshot.getId() : UUID.randomUUID();
        UUID submissionId = UUID.randomUUID();
        String frontKey = "kyc/" + caseId + "/" + submissionId
                + "/front-" + UUID.randomUUID() + "." + files.frontExtension();
        String backKey = files.backBytes() != null
                ? "kyc/" + caseId + "/" + submissionId
                + "/back-" + UUID.randomUUID() + "." + files.backExtension()
                : null;

        List<String> attemptedKeys = new ArrayList<>();
        try {
            attemptedKeys.add(frontKey);
            storageService.store(frontKey, new ByteArrayInputStream(files.frontBytes()),
                    files.frontBytes().length, files.frontContentType(), files.frontSha256());

            if (backKey != null) {
                attemptedKeys.add(backKey);
                storageService.store(backKey, new ByteArrayInputStream(files.backBytes()),
                        files.backBytes().length, files.backContentType(), files.backSha256());
            }

            KycDocument saved = submissionPersistence.persistSubmission(
                    userId, caseId, submissionId, request, canonicalDocumentType, files, frontKey, backKey);

            UUID effectiveCaseId = saved.getKycCase() != null && saved.getKycCase().getId() != null
                    ? saved.getKycCase().getId() : caseId;
            log.info("KYC submission stored for user {} case {}", userId, effectiveCaseId);

            return KycSubmissionResponse.builder()
                    .kycId(effectiveCaseId.toString())
                    .submissionId(saved.getId() != null ? saved.getId().toString() : submissionId.toString())
                    .status(KycStatus.SUBMITTED.name())
                    .message(SUBMIT_MESSAGE)
                    .build();
        } catch (Exception e) {
            compensateUploadedObjects(attemptedKeys, userId, caseId);
            log.warn("KYC submission failed for user {} case {} reason={}", userId, caseId, e.getClass().getSimpleName());
            if (e instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            throw new StorageException("Failed to store KYC submission. Please try again.", e);
        }
    }

    @Transactional(readOnly = true)
    public KycStatusResponse getKycStatus(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found"));

        KycCase kc = kycCaseRepository.findByUserId(userId).orElse(null);
        KycStatus status = kc != null && kc.getStatus() != null
                ? kc.getStatus()
                : (user.getKycStatus() != null ? user.getKycStatus() : KycStatus.UNVERIFIED);

        KycDocument current = null;
        if (kc != null) {
            current = kycDocumentRepository.findCurrentByCaseId(kc.getId()).orElse(null);
        }

        List<String> documents = new ArrayList<>();
        if (current != null) {
            if (current.getDocumentFrontPath() != null) {
                documents.add("documentFront");
            }
            if (current.getDocumentBackPath() != null) {
                documents.add("documentBack");
            }
        }

        String customerReason = (status == KycStatus.REJECTED || status == KycStatus.RESUBMISSIONREQUIRED)
                && current != null ? current.getCustomerMessage() : null;

        return KycStatusResponse.builder()
                .status(status)
                .documents(List.copyOf(documents))
                .caseId(kc != null ? kc.getId().toString() : null)
                .version(kc != null ? kc.getVersion() : null)
                .rejectionReason(customerReason)
                .build();
    }

    private User lockUser(UUID userId) {
        User user = entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE);
        if (user == null) {
            throw new ResourceNotFoundException("User not found");
        }
        return user;
    }

    private void assertSubmissionAllowed(KycStatus status) {
        switch (status) {
            case UNVERIFIED, PENDING, INITIATED, RESUBMISSIONREQUIRED -> {
            }
            case VERIFIED -> throw new ConflictException("KYC has already been verified");
            case SUBMITTED -> throw new ConflictException("KYC submission is already under review");
            case REJECTED -> throw new ConflictException(
                    "KYC was rejected. Re-initiate KYC before submitting new documents");
            default -> throw new ConflictException("KYC cannot accept a submission in its current state");
        }
    }

    private String validateSubmissionMetadata(KycSubmissionRequest request) {
        if (request == null) {
            throw new ValidationException("KYC submission details are required");
        }
        String fullName = request.getFullName() == null ? "" : request.getFullName().trim();
        if (fullName.length() < 2 || fullName.length() > 200) {
            throw new ValidationException("fullName must be between 2 and 200 characters");
        }
        LocalDate dob = request.getDob();
        if (dob == null) {
            throw new ValidationException("dob is required");
        }
        LocalDate today = LocalDate.now(clock);
        if (!dob.isBefore(today)) {
            throw new ValidationException("dob must be in the past");
        }
        if (Period.between(dob, today).getYears() < 18) {
            throw new ValidationException("Applicant must be at least 18 years old");
        }
        String docNumber = request.getDocumentNumber() == null ? "" : request.getDocumentNumber().trim();
        if (docNumber.length() < 3 || docNumber.length() > 64 || !docNumber.matches("^[A-Za-z0-9 -]+$")) {
            throw new ValidationException("documentNumber format or length is invalid");
        }
        return documentValidator.normalizeDocumentType(request.getDocumentType());
    }

    private void compensateUploadedObjects(List<String> keys, UUID userId, UUID caseId) {
        List<String> failedDeletes = new java.util.ArrayList<>();
        for (String key : keys) {
            try {
                storageService.delete(key);
            } catch (Exception ex) {
                failedDeletes.add(key);
                log.warn("Orphan compensation delete failed for KYC submission of user {} case {}: {}",
                        userId, caseId, ex.getClass().getSimpleName());
            }
        }
        if (!failedDeletes.isEmpty()) {
            try {
                storageCleanupService.recordFailedDeletes(failedDeletes, "COMPENSATION_DELETE_FAILED");
            } catch (Exception ex) {
                log.error("Failed to persist orphan cleanup tasks for KYC submission: {}",
                        ex.getClass().getSimpleName(), ex);
            }
        }
    }
}
