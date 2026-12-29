package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.model.entity.KycStorageCleanupTask;
import com.javaguy.nhx.repository.KycStorageCleanupTaskRepository;
import com.javaguy.nhx.service.storage.DocumentStorageService;
import com.javaguy.nhx.exception.custom.StorageException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class KycStorageCleanupServiceTest {

    private KycStorageCleanupTaskRepository repository;
    private DocumentStorageService storageService;
    private KycStorageCleanupService service;

    @BeforeEach
    void setUp() {
        repository = mock(KycStorageCleanupTaskRepository.class);
        storageService = mock(DocumentStorageService.class);
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        when(txManager.getTransaction(any())).thenAnswer(inv -> new SimpleTransactionStatus());
        service = new KycStorageCleanupService(repository, storageService,
                Clock.fixed(Instant.parse("2026-12-29T12:00:00Z"), ZoneOffset.UTC), txManager);
    }

    @Test
    void recordFailedDeletesPersistsUniqueCleanupRows() {
        when(repository.findByObjectKey("kyc/a/front.png")).thenReturn(Optional.empty());
        when(repository.save(any(KycStorageCleanupTask.class))).thenAnswer(inv -> inv.getArgument(0));

        service.recordFailedDeletes(List.of("kyc/a/front.png"), "COMPENSATION_DELETE_FAILED");

        verify(repository).save(argThat(t -> t.getObjectKey().equals("kyc/a/front.png")
                && t.getAttempts() == 0 && t.getNextAttemptAt().isAfter(t.getCreatedAt())));
    }

    @Test
    void processBatchDeletesObjectAndRemovesTaskOnSuccessAndBacksOffOnFailure() {
        KycStorageCleanupTask ok = task("kyc/a/ok.png");
        KycStorageCleanupTask fail = task("kyc/a/fail.png");
        when(repository.findDue(any(), any())).thenReturn(List.of(ok, fail));
        doThrow(new StorageException("storage offline")).when(storageService).delete(fail.getObjectKey());
        when(repository.findById(fail.getId())).thenReturn(Optional.of(fail));

        int completed = service.processBatch();

        assertThat(completed).isEqualTo(1);
        verify(repository).deleteById(ok.getId());
        verify(repository, never()).deleteById(fail.getId());
        assertThat(fail.getAttempts()).isEqualTo(1);
        assertThat(fail.getNextAttemptAt()).isAfter(Instant.parse("2026-12-29T12:00:00Z"));
        assertThat(fail.getLastError()).doesNotContain("kyc/a");
    }

    private KycStorageCleanupTask task(String key) {
        Instant now = Instant.parse("2026-12-29T11:59:00Z");
        return KycStorageCleanupTask.builder()
                .id(UUID.randomUUID()).objectKey(key).reason("COMPENSATION_DELETE_FAILED")
                .attempts(0).nextAttemptAt(now).createdAt(now).build();
    }
}
