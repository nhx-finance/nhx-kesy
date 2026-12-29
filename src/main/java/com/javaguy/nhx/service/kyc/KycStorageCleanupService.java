package com.javaguy.nhx.service.kyc;

import com.javaguy.nhx.model.entity.KycStorageCleanupTask;
import com.javaguy.nhx.repository.KycStorageCleanupTaskRepository;
import com.javaguy.nhx.service.storage.DocumentStorageService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

@Service
public class KycStorageCleanupService {

    private final KycStorageCleanupTaskRepository repository;
    private final DocumentStorageService storageService;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public KycStorageCleanupService(KycStorageCleanupTaskRepository repository,
                                    DocumentStorageService storageService,
                                    Clock clock,
                                    PlatformTransactionManager transactionManager) {
        this.repository = repository;
        this.storageService = storageService;
        this.clock = clock;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @Transactional
    public void recordFailedDeletes(Collection<String> objectKeys, String reason) {
        if (objectKeys == null || objectKeys.isEmpty()) {
            return;
        }
        Instant now = Instant.now(clock);
        String safeReason = reason == null ? "CLEANUP_REQUIRED" : reason.substring(0, Math.min(64, reason.length()));
        for (String key : objectKeys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            if (repository.findByObjectKey(key).isEmpty()) {
                repository.save(KycStorageCleanupTask.builder()
                        .objectKey(key)
                        .reason(safeReason)
                        .attempts(0)
                        .nextAttemptAt(now.plusSeconds(30))
                        .createdAt(now)
                        .build());
            }
        }
    }

    public int processBatch() {
        Instant now = Instant.now(clock);
        List<TaskRef> due = transactionTemplate.execute(status -> {
            List<KycStorageCleanupTask> rows = repository.findDue(now, PageRequest.of(0, 50));
            for (KycStorageCleanupTask row : rows) {
                row.setNextAttemptAt(now.plusSeconds(60));
            }
            return rows.stream().map(t -> new TaskRef(t.getId(), t.getObjectKey())).toList();
        });
        if (due == null || due.isEmpty()) {
            return 0;
        }
        int completed = 0;
        for (TaskRef ref : due) {
            try {
                storageService.delete(ref.objectKey());
                transactionTemplate.executeWithoutResult(s -> repository.deleteById(ref.id()));
                completed++;
            } catch (Exception e) {
                transactionTemplate.executeWithoutResult(s -> repository.findById(ref.id()).ifPresent(row -> {
                    int attempts = row.getAttempts() + 1;
                    long backoffSeconds = Math.min(3600L, 30L * (1L << Math.min(attempts, 7)));
                    row.setAttempts(attempts);
                    row.setNextAttemptAt(Instant.now(clock).plus(Duration.ofSeconds(backoffSeconds)));
                    row.setLastError(e.getClass().getSimpleName());
                }));
            }
        }
        return completed;
    }

    private record TaskRef(UUID id, String objectKey) {
    }
}
