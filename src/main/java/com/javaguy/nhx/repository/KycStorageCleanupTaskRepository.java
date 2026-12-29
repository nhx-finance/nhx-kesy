package com.javaguy.nhx.repository;

import com.javaguy.nhx.model.entity.KycStorageCleanupTask;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface KycStorageCleanupTaskRepository extends JpaRepository<KycStorageCleanupTask, UUID> {

    Optional<KycStorageCleanupTask> findByObjectKey(String objectKey);

    @Query("select t from KycStorageCleanupTask t where t.nextAttemptAt <= :now order by t.nextAttemptAt asc")
    List<KycStorageCleanupTask> findDue(@Param("now") Instant now, Pageable pageable);
}
