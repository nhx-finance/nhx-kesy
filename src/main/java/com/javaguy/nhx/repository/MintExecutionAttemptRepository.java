package com.javaguy.nhx.repository;

import com.javaguy.nhx.model.entity.MintExecutionAttempt;
import com.javaguy.nhx.model.enums.ExecutionAttemptStatus;
import com.javaguy.nhx.model.enums.MintStep;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MintExecutionAttemptRepository extends JpaRepository<MintExecutionAttempt, UUID> {
    Optional<MintExecutionAttempt> findByMintIdAndStep(UUID mintId, MintStep step);

    List<MintExecutionAttempt> findByMintIdOrderByStartedAtAsc(UUID mintId);

    List<MintExecutionAttempt> findByStatusInAndNextPollAtLessThanEqualOrderByNextPollAtAsc(
            Collection<ExecutionAttemptStatus> statuses, Instant now, Pageable pageable);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select a from MintExecutionAttempt a where a.id = :id")
    Optional<MintExecutionAttempt> findByIdForUpdate(@Param("id") UUID id);
}
