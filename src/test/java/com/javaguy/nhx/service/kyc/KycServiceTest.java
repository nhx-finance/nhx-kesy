package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.config.properties.AppProperties;
import com.javaguy.nhx.exception.custom.AccountDisabledException;
import com.javaguy.nhx.exception.custom.BaseException;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.exception.custom.InvalidDocumentException;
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
import com.javaguy.nhx.service.email.outbox.NotificationOutboxService;
import com.javaguy.nhx.service.storage.DocumentStorageService;
import com.javaguy.nhx.service.storage.StoredObject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KycServiceTest {

    @Mock private UserRepository userRepository;
    @Mock private KycCaseRepository kycCaseRepository;
    @Mock private KycDocumentRepository kycDocumentRepository;
    @Mock private KycAuditEventRepository kycAuditEventRepository;
    @Mock private EntityManager entityManager;
    @Mock private KycSubmissionPersistence submissionPersistence;
    @Mock private DocumentStorageService storageService;
    @Mock private NotificationOutboxService notificationOutboxService;
    @Mock private MalwareScanner malwareScanner;
    @Mock private KycStorageCleanupService storageCleanupService;

    private Clock clock;
    private KycService kycService;

    private UUID userId;
    private User user;

    @BeforeEach
    void setUp() {
        clock = KycTestFixtures.fixedClock();
        KycDocumentValidator validator = new KycDocumentValidator(KycTestFixtures.defaultProperties(), malwareScanner);
        lenient().when(malwareScanner.scan(any(), any())).thenReturn(MalwareScanResult.cleanResult());

        kycService = new KycService(userRepository, kycCaseRepository, kycDocumentRepository,
                kycAuditEventRepository, entityManager, submissionPersistence, storageService, validator, clock, storageCleanupService);

        userId = UUID.randomUUID();
        user = User.builder()
                .id(userId)
                .email("applicant@example.com")
                .firstName("Jane")
                .enabled(true)
                .kycStatus(KycStatus.UNVERIFIED)
                .build();

        lenient().when(storageService.store(anyString(), any(), anyLong(), anyString(), anyString()))
                .thenAnswer(inv -> new StoredObject(inv.getArgument(0), inv.getArgument(2), "etag-1"));
    }

    @Test
    void initiateKyc_fromUnverifiedCreatesCaseAndReturnsCaseIdNotUserId() {
        when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.empty());

        Map<String, String> result = kycService.initiateKyc(userId);

        assertEquals(KycStatus.INITIATED.name(), result.get("status"));
        assertNotEquals(userId.toString(), result.get("kycId"));
        UUID returnedCaseId = UUID.fromString(result.get("kycId"));
        assertEquals(KycStatus.INITIATED, user.getKycStatus());
        verify(entityManager).persist(argThat(e -> e instanceof KycCase kc && kc.getId().equals(returnedCaseId)));
        verify(userRepository).save(user);
        verify(kycAuditEventRepository).save(argThat(e -> e.getAction().equals("CASE_INITIATED")
                && e.getFromStatus() == KycStatus.UNVERIFIED && e.getToStatus() == KycStatus.INITIATED
                && e.getActorUserId().equals(userId)));
    }

    @Test
    void initiateKyc_fromVerifiedThrows409AndNeverDowngrades() {
        user.setKycStatus(KycStatus.VERIFIED);
        when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(caseWith(KycStatus.VERIFIED)));

        assertEquals(409, assertThrows(ConflictException.class,
                () -> kycService.initiateKyc(userId)).getStatus().value());
        assertEquals(KycStatus.VERIFIED, user.getKycStatus());
        verify(userRepository, never()).save(any());
        verify(entityManager, never()).persist(any());
    }

    @Test
    void initiateKyc_caseVerifiedEvenIfUserFlagStaleThrows409() {
        user.setKycStatus(KycStatus.SUBMITTED);
        when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(caseWith(KycStatus.VERIFIED)));

        assertThrows(ConflictException.class, () -> kycService.initiateKyc(userId));
        assertEquals(KycStatus.SUBMITTED, user.getKycStatus());
    }

    @Test
    void initiateKyc_submittedCaseReturnedUnchangedWithoutDowngrade() {
        user.setKycStatus(KycStatus.SUBMITTED);
        KycCase existing = caseWith(KycStatus.SUBMITTED);
        when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(existing));

        Map<String, String> result = kycService.initiateKyc(userId);

        assertEquals(existing.getId().toString(), result.get("kycId"));
        assertEquals("SUBMITTED", result.get("status"));
        assertEquals(KycStatus.SUBMITTED, user.getKycStatus());
        assertEquals(KycStatus.SUBMITTED, existing.getStatus());
        verify(entityManager, never()).persist(any());
    }

    @Test
    void initiateKyc_initiatedIsIdempotent() {
        user.setKycStatus(KycStatus.INITIATED);
        KycCase existing = caseWith(KycStatus.INITIATED);
        when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(existing));

        Map<String, String> result = kycService.initiateKyc(userId);

        assertEquals(existing.getId().toString(), result.get("kycId"));
        assertEquals("INITIATED", result.get("status"));
        verify(entityManager, never()).persist(any());
        verify(userRepository, never()).save(any());
    }

    @Test
    void initiateKyc_fromResubmissionRequiredAndRejectedTransitionsToInitiatedWithAudit() {
        for (KycStatus start : List.of(KycStatus.RESUBMISSIONREQUIRED, KycStatus.REJECTED)) {
            user.setKycStatus(start);
            KycCase existing = caseWith(start);
            when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
            when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(existing));

            Map<String, String> result = kycService.initiateKyc(userId);

            assertEquals(existing.getId().toString(), result.get("kycId"));
            assertEquals("INITIATED", result.get("status"));
            assertEquals(KycStatus.INITIATED, user.getKycStatus());
            assertEquals(KycStatus.INITIATED, existing.getStatus());
        }
        verify(kycAuditEventRepository, times(2)).save(argThat(e -> e.getFromStatus() != KycStatus.INITIATED
                && e.getToStatus() == KycStatus.INITIATED));
    }

    @Test
    void initiateKyc_disabledOrMissingUserRejected() {
        when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(null);
        assertThrows(ResourceNotFoundException.class, () -> kycService.initiateKyc(userId));

        user.setEnabled(false);
        when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        AccountDisabledException disabled = assertThrows(AccountDisabledException.class,
                () -> kycService.initiateKyc(userId));
        assertEquals(403, disabled.getStatus().value());
    }

    @Test
    void submitDocuments_happyPathReturnsCaseIdAndSubmissionId() {
        user.setKycStatus(KycStatus.INITIATED);
        KycCase kc = caseWith(KycStatus.INITIATED);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(kc));
        when(submissionPersistence.persistSubmission(eq(userId), eq(kc.getId()), any(UUID.class),
                any(KycSubmissionRequest.class), eq("PASSPORT"), any(ValidatedKycFiles.class), anyString(), isNull()))
                .thenAnswer(inv -> KycDocument.builder()
                        .id(inv.getArgument(2))
                        .kycCase(kc)
                        .status(KycStatus.SUBMITTED)
                        .build());

        KycSubmissionResponse response = kycService.submitDocuments(
                userId, KycTestFixtures.passportRequest(), KycTestFixtures.frontPng(), null);

        assertEquals(kc.getId().toString(), response.getKycId());
        assertNotNull(response.getSubmissionId());
        assertNotEquals(response.getKycId(), response.getSubmissionId());
        assertEquals("SUBMITTED", response.getStatus());
        verify(storageService, times(1)).store(anyString(), any(), anyLong(), eq("image/png"), anyString());
    }

    @Test
    void submitDocuments_backUploadFailureDeletesUploadedFrontAndNeverPersistsDbRow() {
        user.setKycStatus(KycStatus.INITIATED);
        KycCase kc = caseWith(KycStatus.INITIATED);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(kc));
        doThrow(new StorageException("blob unavailable")).when(storageService)
                .store(argThat(k -> k.contains("/back-")), any(), anyLong(), anyString(), anyString());

        StorageException ex = assertThrows(StorageException.class, () -> kycService.submitDocuments(
                userId, KycTestFixtures.nationalIdRequest(), KycTestFixtures.frontPng(), KycTestFixtures.backPng()));

        assertEquals(503, ex.getStatus().value());
        verify(storageService).delete(argThat(k -> k.contains("/front-")));
        verify(storageService).delete(argThat(k -> k.contains("/back-")));
        verifyNoInteractions(submissionPersistence);
    }

    @Test
    void submitDocuments_dbConflictAfterBothUploadsDeletesBothBlobsAndRethrowsOriginalConflict() {
        user.setKycStatus(KycStatus.INITIATED);
        KycCase kc = caseWith(KycStatus.INITIATED);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(kc));
        ConflictException original = new ConflictException("Already under review");
        when(submissionPersistence.persistSubmission(any(), any(), any(), any(), any(), any(), anyString(), anyString()))
                .thenThrow(original);

        ConflictException thrown = assertThrows(ConflictException.class, () -> kycService.submitDocuments(
                userId, KycTestFixtures.nationalIdRequest(), KycTestFixtures.frontPng(), KycTestFixtures.backPng()));

        assertSame(original, thrown);
        verify(storageService).delete(argThat(k -> k.contains("/front-")));
        verify(storageService).delete(argThat(k -> k.contains("/back-")));
        verify(storageService, times(2)).delete(anyString());
    }

    @Test
    void submitDocuments_dbUnexpectedFailureCompensatesAndRethrowsOriginalException() {
        user.setKycStatus(KycStatus.INITIATED);
        KycCase kc = caseWith(KycStatus.INITIATED);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(kc));
        when(submissionPersistence.persistSubmission(any(), any(), any(), any(), any(), any(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("constraint"));

        assertThrows(IllegalStateException.class, () -> kycService.submitDocuments(
                userId, KycTestFixtures.nationalIdRequest(), KycTestFixtures.frontPng(), KycTestFixtures.backPng()));

        verify(storageService, times(2)).delete(anyString());
    }

    @Test
    void submitDocuments_concurrentRaceWithRealPersistenceBeanCompensatesAndThrows409() {
        user.setKycStatus(KycStatus.INITIATED);
        KycCase preCase = caseWith(KycStatus.INITIATED);
        KycCase racedCase = KycCase.builder().id(preCase.getId()).user(user).status(KycStatus.SUBMITTED).build();

        KycSubmissionPersistence realPersistence = new KycSubmissionPersistence(
                entityManager, kycCaseRepository, kycDocumentRepository, kycAuditEventRepository,
                notificationOutboxService, clock, new AppProperties(null, null, null, null, null));
        KycDocumentValidator validator = new KycDocumentValidator(KycTestFixtures.defaultProperties(), malwareScanner);
        KycService serviceWithRealTx = new KycService(userRepository, kycCaseRepository, kycDocumentRepository,
                kycAuditEventRepository, entityManager, realPersistence, storageService, validator, clock, storageCleanupService);

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(preCase));
        when(entityManager.find(User.class, userId, LockModeType.PESSIMISTIC_WRITE)).thenReturn(user);
        when(kycCaseRepository.findByIdForUpdate(preCase.getId())).thenReturn(Optional.of(racedCase));

        ConflictException ex = assertThrows(ConflictException.class, () -> serviceWithRealTx.submitDocuments(
                userId, KycTestFixtures.nationalIdRequest(), KycTestFixtures.frontPng(), KycTestFixtures.backPng()));

        assertEquals(409, ex.getStatus().value());
        verify(storageService, times(2)).store(anyString(), any(), anyLong(), anyString(), anyString());
        verify(storageService, times(2)).delete(anyString());
        verify(entityManager, never()).persist(argThat(o -> o instanceof KycDocument));
        verifyNoInteractions(notificationOutboxService);
    }

    @Test
    void submitDocuments_fileValidationAndMalwareFailuresHappenBeforeUpload() {
        user.setKycStatus(KycStatus.INITIATED);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(caseWith(KycStatus.INITIATED)));

        MockMultipartFile oversized = new MockMultipartFile("documentFront", "big.png", MediaType.IMAGE_PNG_VALUE,
                new byte[11 * 1024 * 1024]);
        assertThrows(InvalidDocumentException.class, () -> kycService.submitDocuments(
                userId, KycTestFixtures.passportRequest(), oversized, null));

        MockMultipartFile spoofed = new MockMultipartFile("documentFront", "fake.jpg", "image/jpeg", "hello".getBytes());
        assertThrows(InvalidDocumentException.class, () -> kycService.submitDocuments(
                userId, KycTestFixtures.passportRequest(), spoofed, null));

        when(malwareScanner.scan(any(), any())).thenReturn(MalwareScanResult.malicious("Virus"));
        assertThrows(InvalidDocumentException.class, () -> kycService.submitDocuments(
                userId, KycTestFixtures.passportRequest(), KycTestFixtures.frontPng(), null));

        verify(storageService, never()).store(anyString(), any(), anyLong(), anyString(), anyString());
        verifyNoInteractions(submissionPersistence);
    }

    @Test
    void submitDocuments_ageBoundary17y364dRejectedExact18Accepted() {
        user.setKycStatus(KycStatus.INITIATED);
        KycCase kc = caseWith(KycStatus.INITIATED);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(kc));

        KycSubmissionRequest tooYoung = KycTestFixtures.passportRequest();
        tooYoung.setDob(LocalDate.of(2008, 6, 16));
        assertThrows(ValidationException.class, () -> kycService.submitDocuments(
                userId, tooYoung, KycTestFixtures.frontPng(), null));
        verify(storageService, never()).store(anyString(), any(), anyLong(), anyString(), anyString());

        KycSubmissionRequest exact18 = KycTestFixtures.passportRequest();
        exact18.setDob(LocalDate.of(2008, 6, 15));
        when(submissionPersistence.persistSubmission(any(), any(), any(), any(), any(), any(), anyString(), isNull()))
                .thenAnswer(inv -> KycDocument.builder().id(inv.getArgument(2)).kycCase(kc).build());
        assertDoesNotThrow(() -> kycService.submitDocuments(userId, exact18, KycTestFixtures.frontPng(), null));

        KycSubmissionRequest futureDob = KycTestFixtures.passportRequest();
        futureDob.setDob(LocalDate.of(2027, 1, 1));
        assertThrows(ValidationException.class, () -> kycService.submitDocuments(
                userId, futureDob, KycTestFixtures.frontPng(), null));
    }

    @Test
    void submitDocuments_invalidStatesRejectedWithoutUpload() {
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        for (KycStatus blocked : List.of(KycStatus.VERIFIED, KycStatus.SUBMITTED, KycStatus.REJECTED)) {
            user.setKycStatus(blocked);
            when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(caseWith(blocked)));
            assertThrows(ConflictException.class, () -> kycService.submitDocuments(
                    userId, KycTestFixtures.passportRequest(), KycTestFixtures.frontPng(), null));
        }
        verify(storageService, never()).store(anyString(), any(), anyLong(), anyString(), anyString());
    }

    @Test
    void getKycStatus_usesCaseStatusCurrentDocumentsAndCustomerSafeMessageOnly() {
        user.setKycStatus(KycStatus.REJECTED);
        KycCase kc = KycCase.builder().id(UUID.randomUUID()).user(user).status(KycStatus.REJECTED).version(4).build();
        KycDocument current = KycDocument.builder()
                .id(UUID.randomUUID())
                .kycCase(kc)
                .user(user)
                .documentFrontPath("kyc/case/sub/front-abc.png")
                .documentBackPath(null)
                .customerMessage("Photo of ID is blurry")
                .internalNotes("SECRET INTERNAL NOTE")
                .status(KycStatus.REJECTED)
                .build();

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(kc));
        when(kycDocumentRepository.findCurrentByCaseId(kc.getId())).thenReturn(Optional.of(current));

        KycStatusResponse response = kycService.getKycStatus(userId);

        assertEquals(KycStatus.REJECTED, response.getStatus());
        assertEquals(kc.getId().toString(), response.getCaseId());
        assertEquals(4L, response.getVersion());
        assertEquals(List.of("documentFront"), response.getDocuments());
        assertEquals("Photo of ID is blurry", response.getRejectionReason());
        assertNotEquals(current.getInternalNotes(), response.getRejectionReason());
    }

    @Test
    void getKycStatus_neverExposesCustomerMessageWhenVerifiedOrUnverifiedAndNoHardcodedBack() {
        user.setKycStatus(KycStatus.VERIFIED);
        KycCase kc = KycCase.builder().id(UUID.randomUUID()).user(user).status(KycStatus.VERIFIED).version(2).build();
        KycDocument current = KycDocument.builder()
                .documentFrontPath("kyc/case/sub/front.png")
                .documentBackPath(null)
                .customerMessage("Should not leak for verified")
                .status(KycStatus.VERIFIED)
                .build();
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(kc));
        when(kycDocumentRepository.findCurrentByCaseId(kc.getId())).thenReturn(Optional.of(current));

        KycStatusResponse response = kycService.getKycStatus(userId);
        assertEquals(KycStatus.VERIFIED, response.getStatus());
        assertEquals(List.of("documentFront"), response.getDocuments());
        assertNull(response.getRejectionReason());
    }

    @Test
    void getKycStatus_unknownUserThrows404() {
        when(userRepository.findById(userId)).thenReturn(Optional.empty());
        assertThrows(ResourceNotFoundException.class, () -> kycService.getKycStatus(userId));
    }

    private KycCase caseWith(KycStatus status) {
        return KycCase.builder().id(UUID.randomUUID()).user(user).status(status).build();
    }


    @Test
    void dbIntegrityViolationAfterUploadIsCompensatedAndRethrownWithoutMaskingAs503() {
        user.setKycStatus(KycStatus.INITIATED);
        KycCase kc = caseWith(KycStatus.INITIATED);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(kc));
        when(submissionPersistence.persistSubmission(any(), any(), any(), any(), any(), any(), anyString(), anyString()))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException("unique uk"));

        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> kycService.submitDocuments(
                userId, KycTestFixtures.nationalIdRequest(), KycTestFixtures.frontPng(), KycTestFixtures.backPng()));

        verify(storageService, times(2)).delete(anyString());
    }

    @Test
    void failedCompensationDeleteIsRecordedInDurableCleanupQueue() {
        user.setKycStatus(KycStatus.INITIATED);
        KycCase kc = caseWith(KycStatus.INITIATED);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(kycCaseRepository.findByUserId(userId)).thenReturn(Optional.of(kc));
        when(submissionPersistence.persistSubmission(any(), any(), any(), any(), any(), any(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("db failure"));
        org.mockito.Mockito.doThrow(new StorageException("azure down"))
                .when(storageService).delete(argThat(k -> k != null && k.contains("/front-")));

        assertThrows(IllegalStateException.class, () -> kycService.submitDocuments(
                userId, KycTestFixtures.nationalIdRequest(), KycTestFixtures.frontPng(), KycTestFixtures.backPng()));

        verify(storageCleanupService).recordFailedDeletes(
                argThat(keys -> keys.size() == 1 && keys.iterator().next().contains("/front-")),
                eq("COMPENSATION_DELETE_FAILED"));
    }

}
