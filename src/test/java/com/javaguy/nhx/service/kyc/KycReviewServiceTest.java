package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.exception.custom.BadRequestException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.ForbiddenException;
import com.javaguy.nhx.model.dto.request.UpdateKycStatusRequest;
import com.javaguy.nhx.model.dto.response.KycCaseAdminResponse;
import com.javaguy.nhx.model.dto.response.KycReviewResponse;
import com.javaguy.nhx.model.entity.KycAuditEvent;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;

import java.lang.reflect.Method;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KycReviewServiceTest {

    @Mock private EntityManager entityManager;
    @Mock private KycCaseRepository kycCaseRepository;
    @Mock private KycDocumentRepository kycDocumentRepository;
    @Mock private KycAuditEventRepository kycAuditEventRepository;
    @Mock private NotificationOutboxService notificationOutboxService;

    private KycReviewService reviewService;
    private UUID ownerId;
    private UUID caseId;
    private UUID docId;
    private UUID reviewerId;
    private User owner;
    private KycCase kc;
    private KycDocument doc;

    @BeforeEach
    void setUp() {
        Clock clock = KycTestFixtures.fixedClock();
        reviewService = new KycReviewService(entityManager, kycCaseRepository, kycDocumentRepository,
                kycAuditEventRepository, notificationOutboxService, clock);

        ownerId = UUID.randomUUID();
        caseId = UUID.randomUUID();
        docId = UUID.randomUUID();
        reviewerId = UUID.randomUUID();

        owner = User.builder().id(ownerId).email("owner@example.com").firstName("Jane")
                .enabled(true).kycStatus(KycStatus.SUBMITTED).build();
        kc = KycCase.builder().id(caseId).user(owner).status(KycStatus.SUBMITTED)
                .currentDocumentId(docId).version(3L).build();
        doc = KycDocument.builder().id(docId).user(owner).kycCase(kc)
                .documentNumber("ABCD987654").status(KycStatus.SUBMITTED)
                .submittedAt(Instant.parse("2026-06-15T11:00:00Z")).current(true).build();
    }

    private void stubLockedHappyPath() {
        when(kycDocumentRepository.findById(docId)).thenReturn(Optional.of(doc));
        when(entityManager.find(User.class, ownerId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(owner);
        when(kycCaseRepository.findByIdForUpdate(caseId)).thenReturn(Optional.of(kc));
    }

    @Test
    void verifiedDecisionSetsReviewerIdentityFixedTimestampStatusAndSafeOutboxOnly() {
        stubLockedHappyPath();
        UpdateKycStatusRequest req = new UpdateKycStatusRequest();
        req.setStatus(KycStatus.VERIFIED);
        req.setReviewerNotes("Internal compliance approval detail");
        req.setExpectedVersion(3L);

        KycReviewResponse response = reviewService.reviewDecision(docId, req, reviewerId);

        assertEquals(KycStatus.VERIFIED, kc.getStatus());
        assertEquals(KycStatus.VERIFIED, doc.getStatus());
        assertEquals(KycStatus.VERIFIED, owner.getKycStatus());
        assertEquals(reviewerId, kc.getReviewerId());
        assertEquals(reviewerId, doc.getReviewerId());
        assertEquals(Instant.parse("2026-06-15T12:00:00Z"), kc.getReviewedAt());
        assertEquals(kc.getReviewedAt(), doc.getReviewedAt());
        assertEquals(Instant.parse("2026-06-15T12:00:00Z"), response.reviewedAt());
        assertEquals("Internal compliance approval detail", doc.getInternalNotes());

        verify(entityManager).flush();
        ArgumentCaptor<KycAuditEvent> auditCaptor = ArgumentCaptor.forClass(KycAuditEvent.class);
        verify(kycAuditEventRepository).save(auditCaptor.capture());
        assertEquals("STATUS_CHANGED", auditCaptor.getValue().getAction());
        assertEquals(KycStatus.SUBMITTED, auditCaptor.getValue().getFromStatus());
        assertEquals(KycStatus.VERIFIED, auditCaptor.getValue().getToStatus());
        assertEquals(reviewerId, auditCaptor.getValue().getActorUserId());
        assertNull(auditCaptor.getValue().getReason());

        ArgumentCaptor<Map<String, Object>> varsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(notificationOutboxService).enqueueForUser(eq(owner), eq(OutboxEventType.KYC_STATUS_CHANGED),
                varsCaptor.capture(), eq("kyc-status:" + caseId + ":VERIFIED:" + docId));
        assertEquals("VERIFIED", varsCaptor.getValue().get("status"));
        assertFalse(varsCaptor.getValue().containsKey("reviewerNotes"));
        assertTrue(!varsCaptor.getValue().containsKey("notes")
                || !String.valueOf(varsCaptor.getValue().get("notes")).contains("compliance"));
    }

    @Test
    void rejectedDecisionEmailsCustomerReasonOnlyNeverInternalReviewerNotes() {
        stubLockedHappyPath();
        UpdateKycStatusRequest req = new UpdateKycStatusRequest();
        req.setStatus(KycStatus.REJECTED);
        req.setRejectionReason("Passport photo page is blurry");
        req.setReviewerNotes("INTERNAL_FRAUD_FLAG_999 do not share");

        reviewService.reviewDecision(docId, req, reviewerId);

        assertEquals(KycStatus.REJECTED, kc.getStatus());
        assertEquals(KycStatus.REJECTED, doc.getStatus());
        assertEquals(KycStatus.REJECTED, owner.getKycStatus());
        assertEquals("Passport photo page is blurry", doc.getCustomerMessage());
        assertEquals("INTERNAL_FRAUD_FLAG_999 do not share", doc.getInternalNotes());

        ArgumentCaptor<Map<String, Object>> varsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(notificationOutboxService).enqueueForUser(eq(owner), eq(OutboxEventType.KYC_STATUS_CHANGED),
                varsCaptor.capture(), anyString());
        Map<String, Object> sentVars = varsCaptor.getValue();
        assertEquals("Passport photo page is blurry", sentVars.get("notes"));
        assertFalse(sentVars.containsValue("INTERNAL_FRAUD_FLAG_999 do not share"));
        for (Object v : sentVars.values()) {
            assertFalse(String.valueOf(v).contains("INTERNAL_FRAUD_FLAG_999"));
        }

        ArgumentCaptor<KycAuditEvent> auditCaptor = ArgumentCaptor.forClass(KycAuditEvent.class);
        verify(kycAuditEventRepository).save(auditCaptor.capture());
        assertEquals("Passport photo page is blurry", auditCaptor.getValue().getReason());
        assertFalse(auditCaptor.getValue().getReason().contains("INTERNAL_FRAUD_FLAG_999"));
    }

    @Test
    void resubmissionRequiredRequiresReasonAndSetsCaseAndUserStatus() {
        stubLockedHappyPath();
        UpdateKycStatusRequest req = new UpdateKycStatusRequest();
        req.setStatus(KycStatus.RESUBMISSIONREQUIRED);
        req.setRejectionReason("Upload clearer back side");

        reviewService.reviewDecision(docId, req, reviewerId);

        assertEquals(KycStatus.RESUBMISSIONREQUIRED, kc.getStatus());
        assertEquals(KycStatus.RESUBMISSIONREQUIRED, doc.getStatus());
        assertEquals(KycStatus.RESUBMISSIONREQUIRED, owner.getKycStatus());
        assertEquals("Upload clearer back side", doc.getCustomerMessage());
    }

    @Test
    void oldSupersededSubmissionDecisionRejectedWithoutTouchingCaseOrUserStatus() {
        UUID oldDocId = UUID.randomUUID();
        KycDocument oldDoc = KycDocument.builder().id(oldDocId).user(owner).kycCase(kc)
                .status(KycStatus.SUPERSEDED).current(false).build();
        kc.setCurrentDocumentId(docId);
        owner.setKycStatus(KycStatus.SUBMITTED);

        when(kycDocumentRepository.findById(oldDocId)).thenReturn(Optional.of(oldDoc));
        when(entityManager.find(User.class, ownerId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(owner);
        when(kycCaseRepository.findByIdForUpdate(caseId)).thenReturn(Optional.of(kc));

        UpdateKycStatusRequest req = new UpdateKycStatusRequest();
        req.setStatus(KycStatus.REJECTED);
        req.setRejectionReason("Trying to review old doc");

        assertThrows(ConflictException.class, () -> reviewService.reviewDecision(oldDocId, req, reviewerId));

        assertEquals(KycStatus.SUBMITTED, kc.getStatus());
        assertEquals(KycStatus.SUBMITTED, owner.getKycStatus());
        assertEquals(KycStatus.SUPERSEDED, oldDoc.getStatus());
        assertEquals(KycStatus.SUBMITTED, doc.getStatus());
        verifyNoInteractions(notificationOutboxService);
        verify(kycAuditEventRepository, never()).save(any());
    }

    @Test
    void repeatDecisionOnAlreadyReviewedSubmissionRejected() {
        kc.setStatus(KycStatus.VERIFIED);
        doc.setStatus(KycStatus.VERIFIED);
        stubLockedHappyPath();

        UpdateKycStatusRequest req = new UpdateKycStatusRequest();
        req.setStatus(KycStatus.REJECTED);
        req.setRejectionReason("Second decision");

        assertEquals(409, assertThrows(ConflictException.class,
                () -> reviewService.reviewDecision(docId, req, reviewerId)).getStatus().value());
        assertEquals(KycStatus.VERIFIED, kc.getStatus());
        verifyNoInteractions(notificationOutboxService);
    }

    @Test
    void illegalTargetsAndNonSubmittedCaseStateRejected() {
        stubLockedHappyPath();
        for (KycStatus illegal : List.of(KycStatus.UNVERIFIED, KycStatus.INITIATED, KycStatus.SUBMITTED,
                KycStatus.SUPERSEDED, KycStatus.PENDING)) {
            UpdateKycStatusRequest req = new UpdateKycStatusRequest();
            req.setStatus(illegal);
            assertThrows(BadRequestException.class,
                    () -> reviewService.reviewDecision(docId, req, reviewerId));
        }

        kc.setStatus(KycStatus.INITIATED);
        UpdateKycStatusRequest verifyReq = new UpdateKycStatusRequest();
        verifyReq.setStatus(KycStatus.VERIFIED);
        assertThrows(ConflictException.class, () -> reviewService.reviewDecision(docId, verifyReq, reviewerId));

        assertEquals(KycStatus.SUBMITTED, doc.getStatus());
        verifyNoInteractions(notificationOutboxService);
    }

    @Test
    void staleExpectedVersionRejectedWithoutStateMutationOrOutbox() {
        stubLockedHappyPath();
        UpdateKycStatusRequest req = new UpdateKycStatusRequest();
        req.setStatus(KycStatus.VERIFIED);
        req.setExpectedVersion(2L);

        ConflictException ex = assertThrows(ConflictException.class,
                () -> reviewService.reviewDecision(docId, req, reviewerId));

        assertEquals(409, ex.getStatus().value());
        assertEquals(KycStatus.SUBMITTED, kc.getStatus());
        assertEquals(KycStatus.SUBMITTED, doc.getStatus());
        assertEquals(KycStatus.SUBMITTED, owner.getKycStatus());
        assertEquals(3L, kc.getVersion());
        verify(entityManager, never()).flush();
        verifyNoInteractions(notificationOutboxService);
        verify(kycAuditEventRepository, never()).save(any());
    }

    @Test
    void missingReasonOnRejectedOrResubmissionRejectedWith400() {
        stubLockedHappyPath();
        for (KycStatus target : List.of(KycStatus.REJECTED, KycStatus.RESUBMISSIONREQUIRED)) {
            UpdateKycStatusRequest req = new UpdateKycStatusRequest();
            req.setStatus(target);
            req.setReviewerNotes("only internal notes");
            assertThrows(BadRequestException.class,
                    () -> reviewService.reviewDecision(docId, req, reviewerId));
        }
        assertEquals(KycStatus.SUBMITTED, kc.getStatus());
        assertNull(doc.getInternalNotes());
        verifyNoInteractions(notificationOutboxService);
    }

    @Test
    void reviewerCannotReviewOwnKyc() {
        stubLockedHappyPath();
        UpdateKycStatusRequest req = new UpdateKycStatusRequest();
        req.setStatus(KycStatus.VERIFIED);

        assertThrows(ForbiddenException.class,
                () -> reviewService.reviewDecision(docId, req, ownerId));
        assertEquals(KycStatus.SUBMITTED, kc.getStatus());
        verifyNoInteractions(notificationOutboxService);
    }

    @Test
    void caseIdAlsoAcceptedAndResolvesCurrentSubmission() {
        stubLockedHappyPath();
        when(kycDocumentRepository.findById(caseId)).thenReturn(Optional.empty());
        when(kycCaseRepository.findById(caseId)).thenReturn(Optional.of(kc));
        when(kycDocumentRepository.findById(docId)).thenReturn(Optional.of(doc));

        UpdateKycStatusRequest req = new UpdateKycStatusRequest();
        req.setStatus(KycStatus.VERIFIED);

        KycReviewResponse response = reviewService.reviewDecision(caseId, req, reviewerId);
        assertEquals(caseId, response.caseId());
        assertEquals(docId, response.submissionId());
        assertEquals(KycStatus.VERIFIED, response.status());
    }

    @Test
    void listCasesMapsCaseStatusAndMaskedDocumentNumberOnly() {
                when(kycDocumentRepository.findCurrentByCaseStatus(eq(KycStatus.SUBMITTED), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(doc)));

        var result = reviewService.listCases(KycStatus.SUBMITTED, 0, 20);

        assertEquals(1, result.getTotalElements());
        KycCaseAdminResponse item = result.getContent().get(0);
        assertEquals(caseId, item.caseId());
        assertEquals(KycStatus.SUBMITTED, item.status());
        assertEquals("****7654", item.documentNumberMasked());
        assertEquals(3L, item.version());
        assertFalse(item.toString().contains("ABCD987654"));
    }

    @Test
    void auditRepositoryExposesNoDeleteMethods() {
        for (Method m : KycAuditEventRepository.class.getMethods()) {
            assertFalse(m.getName().toLowerCase().startsWith("delete"), m.getName());
        }
    }

}
