package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.BaseIntegrationTest;
import com.javaguy.nhx.exception.custom.ConflictException;
import com.javaguy.nhx.model.dto.request.KycSubmissionRequest;
import com.javaguy.nhx.model.dto.request.UpdateKycStatusRequest;
import com.javaguy.nhx.model.dto.response.KycSubmissionResponse;
import com.javaguy.nhx.model.entity.KycAuditEvent;
import com.javaguy.nhx.model.entity.KycCase;
import com.javaguy.nhx.model.entity.KycDocument;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.KycStatus;
import com.javaguy.nhx.model.enums.OutboxEventType;
import com.javaguy.nhx.repository.KycAuditEventRepository;
import com.javaguy.nhx.repository.KycCaseRepository;
import com.javaguy.nhx.repository.KycDocumentRepository;
import com.javaguy.nhx.repository.UserRepository;
import com.javaguy.nhx.service.email.outbox.NotificationOutbox;
import com.javaguy.nhx.service.email.outbox.NotificationOutboxRepository;
import com.javaguy.nhx.service.email.outbox.OutboxEmailSender;
import com.javaguy.nhx.service.storage.DocumentStorageService;
import com.javaguy.nhx.service.storage.LocalFileStorageService;
import jakarta.mail.Session;
import jakarta.mail.internet.MimeMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.MailSendException;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Runs in the parent merged repository (requires sibling V3-V5 migrations present on Flyway classpath).
 * In the isolated KYC worktree this class is compile-checked only, never executed.
 */
class KycAggregateIntegrationTest extends BaseIntegrationTest {

    @Autowired private KycService kycService;
    @Autowired private KycReviewService kycReviewService;
    @Autowired private KycSubmissionPersistence submissionPersistence;
    @Autowired private UserRepository userRepository;
    @Autowired private KycCaseRepository kycCaseRepository;
    @Autowired private KycDocumentRepository kycDocumentRepository;
    @Autowired private KycAuditEventRepository kycAuditEventRepository;
    @Autowired private NotificationOutboxRepository outboxRepository;
    @Autowired private OutboxEmailSender outboxEmailSender;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private DocumentStorageService documentStorageService;

    @MockitoBean private JavaMailSender mailSender;

    private Path localStorageRoot;

    @BeforeEach
    void cleanState() {
        jdbcTemplate.execute("TRUNCATE notification_outbox, kyc_audit_events, kyc_documents, kyc_cases, users CASCADE");
        assertInstanceOf(LocalFileStorageService.class, documentStorageService);
        localStorageRoot = Path.of("target", "test-kyc-storage").toAbsolutePath();
    }

    @AfterEach
    void cleanupLocalFiles() throws IOException {
        if (Files.isDirectory(localStorageRoot)) {
            try (var paths = Files.walk(localStorageRoot)) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).filter(p -> !p.equals(localStorageRoot)).toList()) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    @Test
    void oldSubmissionDecisionCannotOverwriteCurrentAfterResubmission() {
        User user = createEnabledUser();
        assertInstanceOf(LocalFileStorageService.class, documentStorageService);

        kycService.initiateKyc(user.getId());
        KycSubmissionResponse first = kycService.submitDocuments(user.getId(), KycTestFixtures.nationalIdRequest(),
                KycTestFixtures.frontPng(), KycTestFixtures.backPng());
        UUID firstDocId = UUID.fromString(first.getSubmissionId());

        UpdateKycStatusRequest reject = new UpdateKycStatusRequest();
        reject.setStatus(KycStatus.REJECTED);
        reject.setRejectionReason("ID back side unreadable");
        reject.setReviewerNotes("INTERNAL_NOTE_ONE");
        UUID reviewer1 = UUID.randomUUID();
        kycReviewService.reviewDecision(firstDocId, reject, reviewer1);

        assertEquals(KycStatus.REJECTED, userRepository.findById(user.getId()).orElseThrow().getKycStatus());
        assertEquals(KycStatus.REJECTED, kycCaseRepository.findByUserId(user.getId()).orElseThrow().getStatus());

        kycService.initiateKyc(user.getId());
        KycSubmissionResponse second = kycService.submitDocuments(user.getId(), KycTestFixtures.nationalIdRequest(),
                new org.springframework.mock.web.MockMultipartFile("documentFront", "front2.png", "image/png",
                        KycTestFixtures.png(0x00AA00)),
                KycTestFixtures.backPng());
        UUID secondDocId = UUID.fromString(second.getSubmissionId());
        assertNotEquals(firstDocId, secondDocId);

        KycDocument oldSnapshot = kycDocumentRepository.findById(firstDocId).orElseThrow();
        KycDocument newCurrent = kycDocumentRepository.findById(secondDocId).orElseThrow();
        assertEquals(KycStatus.SUPERSEDED, oldSnapshot.getStatus());
        assertFalse(oldSnapshot.isCurrent());
        assertEquals(1, oldSnapshot.getSubmissionNumber());
        assertEquals(KycStatus.SUBMITTED, newCurrent.getStatus());
        assertEquals(2, newCurrent.getSubmissionNumber());
        assertTrue(newCurrent.isCurrent());

        UpdateKycStatusRequest staleDecision = new UpdateKycStatusRequest();
        staleDecision.setStatus(KycStatus.VERIFIED);
        assertThrows(ConflictException.class,
                () -> kycReviewService.reviewDecision(firstDocId, staleDecision, UUID.randomUUID()));

        KycCase reloadedCase = kycCaseRepository.findByUserId(user.getId()).orElseThrow();
        assertEquals(KycStatus.SUBMITTED, reloadedCase.getStatus());
        assertEquals(secondDocId, reloadedCase.getCurrentDocumentId());
        assertEquals(KycStatus.SUBMITTED, userRepository.findById(user.getId()).orElseThrow().getKycStatus());
        assertEquals(KycStatus.SUPERSEDED, kycDocumentRepository.findById(firstDocId).orElseThrow().getStatus());
    }

    @Test
    void concurrentDecisionsWithSameExpectedVersionExactlyOneWinsAndWritesOneAuditRow() throws Exception {
        User user = createEnabledUser();
        kycService.initiateKyc(user.getId());
        KycSubmissionResponse submitted = kycService.submitDocuments(user.getId(),
                KycTestFixtures.passportRequest(), KycTestFixtures.frontPng(), null);
        UUID submissionId = UUID.fromString(submitted.getSubmissionId());
        UUID caseId = UUID.fromString(submitted.getKycId());
        long expectedVersion = kycCaseRepository.findById(caseId).orElseThrow().getVersion();

        UpdateKycStatusRequest approve = new UpdateKycStatusRequest();
        approve.setStatus(KycStatus.VERIFIED);
        approve.setReviewerNotes("looks good");
        approve.setExpectedVersion(expectedVersion);

        UpdateKycStatusRequest reject = new UpdateKycStatusRequest();
        reject.setStatus(KycStatus.REJECTED);
        reject.setRejectionReason("Invalid document quality");
        reject.setExpectedVersion(expectedVersion);

        UUID reviewerA = UUID.randomUUID();
        UUID reviewerB = UUID.randomUUID();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch startGate = new CountDownLatch(1);
        try {
            Future<Object> futureA = pool.submit(() -> runDecisionAfterLatch(startGate, submissionId, approve, reviewerA));
            Future<Object> futureB = pool.submit(() -> runDecisionAfterLatch(startGate, submissionId, reject, reviewerB));
            startGate.countDown();

            Object resultA = futureA.get(30, TimeUnit.SECONDS);
            Object resultB = futureB.get(30, TimeUnit.SECONDS);
            List<Object> outcomes = List.of(resultA, resultB);
            long successes = outcomes.stream().filter(o -> !(o instanceof Throwable)).count();
            long conflicts = outcomes.stream().filter(o -> isConflictOutcome(o)).count();
            assertEquals(1L, successes, "Exactly one reviewer decision must succeed");
            assertEquals(1L, conflicts, "Exactly one reviewer decision must fail with conflict");
        } finally {
            pool.shutdownNow();
        }

        KycCase finalCase = kycCaseRepository.findById(caseId).orElseThrow();
        User finalUser = userRepository.findById(user.getId()).orElseThrow();
        assertEquals(finalCase.getStatus(), finalUser.getKycStatus());
        assertTrue(finalCase.getStatus() == KycStatus.VERIFIED || finalCase.getStatus() == KycStatus.REJECTED);

        List<KycAuditEvent> events = kycAuditEventRepository.findByKycCaseIdOrderByCreatedAtAsc(caseId);
        long statusChangedCount = events.stream().filter(e -> e.getAction().equals("STATUS_CHANGED")).count();
        assertEquals(1L, statusChangedCount);
    }

    @Test
    void outboxCommittedAtomicallyWithSubmissionAndSmtpFailureDoesNotRollBackBusinessState() throws Exception {
        User user = createEnabledUser();
        kycService.initiateKyc(user.getId());

        KycSubmissionResponse response = kycService.submitDocuments(user.getId(), KycTestFixtures.passportRequest(),
                KycTestFixtures.frontPng(), null);
        UUID submissionId = UUID.fromString(response.getSubmissionId());

        List<NotificationOutbox> rows = outboxRepository.findAll();
        assertTrue(rows.stream().anyMatch(r -> r.getEventType() == OutboxEventType.KYC_SUBMITTED_USER
                && r.getDedupeKey().equals("kyc-user-submitted:" + submissionId)));
        assertTrue(rows.stream().anyMatch(r -> r.getEventType() == OutboxEventType.KYC_SUBMITTED_ADMIN
                && r.getDedupeKey().equals("kyc-admin-submitted:" + submissionId)));
        verify(mailSender, never()).send(any(MimeMessage.class));

        NotificationOutbox userEmailRow = rows.stream()
                .filter(r -> r.getEventType() == OutboxEventType.KYC_SUBMITTED_USER)
                .findFirst().orElseThrow();
        when(mailSender.createMimeMessage()).thenReturn(new MimeMessage(Session.getInstance(new Properties())));
        doThrow(new MailSendException("SMTP server unavailable")).when(mailSender).send(any(MimeMessage.class));

        assertThrows(MailSendException.class, () -> outboxEmailSender.send(userEmailRow));

        assertEquals(KycStatus.SUBMITTED, kycCaseRepository.findByUserId(user.getId()).orElseThrow().getStatus());
        assertEquals(KycStatus.SUBMITTED, userRepository.findById(user.getId()).orElseThrow().getKycStatus());
        assertEquals(KycStatus.SUBMITTED, kycDocumentRepository.findById(submissionId).orElseThrow().getStatus());
    }

    @Test
    void businessRollbackAlsoRollsBackOutboxRowsAndAuditEvents() {
        User user = createEnabledUser();
        kycService.initiateKyc(user.getId());
        TransactionTemplate template = new TransactionTemplate(transactionManager);

        assertThrows(IllegalStateException.class, () -> template.executeWithoutResult(status -> {
            kycService.submitDocuments(user.getId(), KycTestFixtures.passportRequest(),
                    KycTestFixtures.frontPng(), null);
            throw new IllegalStateException("Force transaction rollback after outbox enqueue");
        }));

        assertEquals(0L, outboxRepository.count(), "Outbox rows must roll back with business data");
        assertEquals(KycStatus.INITIATED, kycCaseRepository.findByUserId(user.getId()).orElseThrow().getStatus());
        assertEquals(0L, jdbcTemplate.queryForObject(
                "SELECT count(*) FROM kyc_documents WHERE status = 'SUBMITTED'", Long.class));
    }

    @Test
    void auditTriggerRejectsUpdateAndDelete() {
        User user = createEnabledUser();
        String caseId = kycService.initiateKyc(user.getId()).get("kycId");
        UUID auditId = kycAuditEventRepository.findByKycCaseIdOrderByCreatedAtAsc(UUID.fromString(caseId))
                .get(0).getId();

        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "UPDATE kyc_audit_events SET action = 'TAMPERED' WHERE id = ?", auditId));
        assertThrows(DataAccessException.class, () -> jdbcTemplate.update(
                "DELETE FROM kyc_audit_events WHERE id = ?", auditId));

        List<KycAuditEvent> remaining = kycAuditEventRepository
                .findByKycCaseIdOrderByCreatedAtAsc(UUID.fromString(caseId));
        assertEquals(1, remaining.size());
        assertEquals("CASE_INITIATED", remaining.get(0).getAction());
    }

    private Object runDecisionAfterLatch(CountDownLatch gate, UUID submissionId,
                                         UpdateKycStatusRequest request, UUID reviewerId) {
        try {
            gate.await(10, TimeUnit.SECONDS);
            return kycReviewService.reviewDecision(submissionId, request, reviewerId);
        } catch (Throwable t) {
            return t;
        }
    }

    private boolean isConflictOutcome(Object outcome) {
        if (!(outcome instanceof Throwable t)) {
            return false;
        }
        if (t instanceof ConflictException) {
            return true;
        }
        Throwable current = t;
        while (current != null) {
            if (current instanceof ConflictException
                    || current instanceof org.springframework.dao.OptimisticLockingFailureException
                    || current instanceof jakarta.persistence.OptimisticLockException
                    || current instanceof org.hibernate.StaleObjectStateException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private User createEnabledUser() {
        return userRepository.save(User.builder()
                .email("user-" + UUID.randomUUID() + "@example.com")
                .passwordHash("hash")
                .firstName("Test")
                .lastName("Applicant")
                .enabled(true)
                .emailVerified(true)
                .termsAccepted(true)
                .kycStatus(KycStatus.UNVERIFIED)
                .createdAt(Instant.now())
                .build());
    }
}
