package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.config.properties.AppProperties;
import com.javaguy.nhx.exception.custom.ConflictException;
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
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KycSubmissionPersistenceTest {

    @Mock private EntityManager entityManager;
    @Mock private KycCaseRepository kycCaseRepository;
    @Mock private KycDocumentRepository kycDocumentRepository;
    @Mock private KycAuditEventRepository kycAuditEventRepository;
    @Mock private NotificationOutboxService notificationOutboxService;

    private KycSubmissionPersistence persistence;
    private Clock clock;
    private User user;
    private UUID userId;

    @BeforeEach
    void setUp() {
        clock = KycTestFixtures.fixedClock();
        persistence = new KycSubmissionPersistence(entityManager, kycCaseRepository, kycDocumentRepository,
                kycAuditEventRepository, notificationOutboxService, clock,
                new AppProperties(null, "https://app.nhx.finance", null, null, null));
        userId = UUID.randomUUID();
        user = User.builder().id(userId).email("u@example.com").firstName("Jane")
                .enabled(true).kycStatus(KycStatus.INITIATED).build();
        lenient().when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
    }

    @Test
    void newSubmissionCreatesCaseDocumentAuditAndOutboxInSameTransaction() {
        UUID caseId = UUID.randomUUID();
        UUID submissionId = UUID.randomUUID();
        ValidatedKycFiles files = new ValidatedKycFiles("NATIONAL_ID",
                new byte[]{1, 2, 3}, "image/png", "png", "a".repeat(64),
                new byte[]{4, 5, 6}, "image/png", "png", "b".repeat(64));

        when(kycCaseRepository.findByIdForUpdate(caseId)).thenReturn(Optional.empty());
        when(kycCaseRepository.findByUserIdForUpdate(userId)).thenReturn(Optional.empty());
        when(kycDocumentRepository.findCurrentByCaseId(caseId)).thenReturn(Optional.empty());
        when(kycDocumentRepository.countByKycCaseId(caseId)).thenReturn(0L);

        KycDocument result = persistence.persistSubmission(userId, caseId, submissionId,
                KycTestFixtures.nationalIdRequest(), "NATIONAL_ID", files, "front-key", "back-key");

        ArgumentCaptor<Object> persistCaptor = ArgumentCaptor.forClass(Object.class);
        verify(entityManager, times(2)).persist(persistCaptor.capture());
        assertTrue(persistCaptor.getAllValues().stream().anyMatch(o -> o instanceof KycCase kc && kc.getId().equals(caseId)));

        assertEquals(KycStatus.SUBMITTED, result.getStatus());
        assertTrue(result.isCurrent());
        assertEquals(1, result.getSubmissionNumber());
        assertEquals(KycStatus.SUBMITTED, user.getKycStatus());
        verify(entityManager, atLeastOnce()).flush();

        verify(kycAuditEventRepository).save(argThat(e -> e.getAction().equals("SUBMISSION_CREATED")
                && e.getToStatus() == KycStatus.SUBMITTED && e.getKycCaseId().equals(caseId)
                && e.getKycDocumentId().equals(submissionId)));

        ArgumentCaptor<Map<String, Object>> adminVars = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Map<String, Object>> userVars = ArgumentCaptor.forClass(Map.class);
        verify(notificationOutboxService).enqueueForAdmin(eq(OutboxEventType.KYC_SUBMITTED_ADMIN),
                adminVars.capture(), eq("kyc-admin-submitted:" + submissionId));
        verify(notificationOutboxService).enqueueForUser(eq(user), eq(OutboxEventType.KYC_SUBMITTED_USER),
                userVars.capture(), eq("kyc-user-submitted:" + submissionId));

        assertEquals(caseId.toString(), adminVars.getValue().get("caseId"));
        assertFalse(adminVars.getValue().containsKey("userEmail"));
        assertEquals("SUBMITTED", userVars.getValue().get("status"));
        assertEquals("Jane", userVars.getValue().get("firstName"));
        assertEquals("2026-06-15T12:00:00Z", adminVars.getValue().get("submittedAt"));
        assertEquals("Jane Applicant", result.getFullName());
        assertEquals("1992-04-10", result.getDob());
        verify(entityManager, times(1)).flush();
        assertEquals(Instant.parse("2026-06-15T12:00:00Z"), result.getSubmittedAt());
    }

    @Test
    void resubmissionMarksPriorDocSupersededAndPreservesSnapshotData() {
        UUID caseId = UUID.randomUUID();
        KycCase kc = KycCase.builder().id(caseId).user(user).status(KycStatus.RESUBMISSIONREQUIRED)
                .currentDocumentId(UUID.randomUUID()).build();
        KycDocument oldDoc = KycDocument.builder()
                .id(kc.getCurrentDocumentId()).kycCase(kc).user(user)
                .fullName("Old Name Snapshot").dob("1990-01-01").documentType("PASSPORT")
                .documentNumber("OLD-999").documentFrontPath("kyc/old/front.png")
                .status(KycStatus.RESUBMISSIONREQUIRED).current(true).submissionNumber(1)
                .build();

        ValidatedKycFiles files = new ValidatedKycFiles("NATIONAL_ID", new byte[]{1}, "image/png", "png",
                "a".repeat(64), new byte[]{2}, "image/png", "png", "b".repeat(64));

        when(kycCaseRepository.findByIdForUpdate(caseId)).thenReturn(Optional.of(kc));
        when(kycDocumentRepository.findCurrentByCaseId(caseId)).thenReturn(Optional.of(oldDoc));
        when(kycDocumentRepository.countByKycCaseId(caseId)).thenReturn(1L);

        UUID newId = UUID.randomUUID();
        KycDocument newDoc = persistence.persistSubmission(userId, caseId, newId,
                KycTestFixtures.nationalIdRequest(), "NATIONAL_ID", files, "kyc/new/front.png", "kyc/new/back.png");

        assertFalse(oldDoc.isCurrent());
        assertEquals(KycStatus.SUPERSEDED, oldDoc.getStatus());
        assertEquals("Old Name Snapshot", oldDoc.getFullName());
        assertEquals("OLD-999", oldDoc.getDocumentNumber());
        assertEquals("kyc/old/front.png", oldDoc.getDocumentFrontPath());

        assertEquals(newId, newDoc.getId());
        assertEquals(2, newDoc.getSubmissionNumber());
        assertEquals(KycStatus.SUBMITTED, newDoc.getStatus());
        assertTrue(newDoc.isCurrent());
        assertEquals(KycStatus.SUBMITTED, kc.getStatus());
        assertEquals(newId, kc.getCurrentDocumentId());
        assertEquals(KycStatus.SUBMITTED, user.getKycStatus());

        InOrder order = inOrder(entityManager);
        order.verify(entityManager).flush();
        order.verify(entityManager).persist(newDoc);
        order.verify(entityManager).flush();
    }

    @Test
    void persistenceRecheckRejectsAlreadySubmittedCaseUnderLock() {
        UUID caseId = UUID.randomUUID();
        user.setKycStatus(KycStatus.SUBMITTED);
        KycCase kc = KycCase.builder().id(caseId).user(user).status(KycStatus.SUBMITTED).build();

        when(kycCaseRepository.findByIdForUpdate(caseId)).thenReturn(Optional.of(kc));

        ValidatedKycFiles files = new ValidatedKycFiles("PASSPORT", new byte[]{1}, "image/png", "png",
                "a".repeat(64), null, null, null, null);

        assertThrows(ConflictException.class, () -> persistence.persistSubmission(
                userId, caseId, UUID.randomUUID(), KycTestFixtures.passportRequest(), "PASSPORT", files,
                "front", null));

        verify(entityManager, never()).persist(argThat(o -> o instanceof KycDocument));
        verifyNoInteractions(notificationOutboxService);
        verify(kycAuditEventRepository, never()).save(any());
    }
}
