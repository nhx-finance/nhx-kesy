package com.javaguy.nhx.service.email.outbox;

import com.javaguy.nhx.model.enums.OutboxEventType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

public interface NotificationOutboxRepository extends JpaRepository<NotificationOutbox, UUID> {

    boolean existsByEventTypeAndDedupeKey(OutboxEventType eventType, String dedupeKey);

    @Query(value = """
            SELECT * FROM notification_outbox
            WHERE (status = 'PENDING' AND next_attempt_at <= :now)
               OR (status = 'PROCESSING' AND locked_at < :staleBefore)
            ORDER BY created_at ASC
            LIMIT 50
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<NotificationOutbox> findClaimableForUpdate(@Param("now") Instant now,
                                                    @Param("staleBefore") Instant staleBefore);
}
