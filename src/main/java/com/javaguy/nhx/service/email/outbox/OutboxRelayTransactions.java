package com.javaguy.nhx.service.email.outbox;

import com.javaguy.nhx.model.enums.OutboxStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class OutboxRelayTransactions {

    private final NotificationOutboxRepository repository;
    private final Clock clock;

    @Transactional
    public List<NotificationOutbox> claimBatch() {
        Instant now = Instant.now(clock);
        List<NotificationOutbox> rows = repository.findClaimableForUpdate(now, now.minusSeconds(120));
        for (NotificationOutbox row : rows) {
            row.setStatus(OutboxStatus.PROCESSING);
            row.setLockedAt(now);
        }
        return rows;
    }

    @Transactional
    public void markSent(UUID id) {
        repository.findById(id).ifPresent(row -> {
            row.setStatus(OutboxStatus.SENT);
            row.setSentAt(Instant.now(clock));
            row.setSensitiveData(null);
            row.setLockedAt(null);
            row.setLastError(null);
        });
    }

    @Transactional
    public OutboxStatus markFailure(UUID id, String safeError) {
        Instant now = Instant.now(clock);
        return repository.findById(id).map(row -> {
            int attempts = row.getAttempts() + 1;
            row.setAttempts(attempts);
            row.setLockedAt(null);
            row.setLastError(safeError);
            if (attempts >= row.getMaxAttempts()) {
                row.setStatus(OutboxStatus.DEAD);
            } else {
                row.setStatus(OutboxStatus.PENDING);
                long backoffSeconds = Math.min(900L, 10L * (1L << Math.min(attempts, 6)));
                row.setNextAttemptAt(now.plus(Duration.ofSeconds(backoffSeconds)));
            }
            return row.getStatus();
        }).orElse(OutboxStatus.DEAD);
    }
}
