package com.javaguy.nhx.repository;

import com.javaguy.nhx.model.entity.KycCase;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface KycCaseRepository extends JpaRepository<KycCase, UUID> {
    Optional<KycCase> findByUserId(UUID userId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select k from KycCase k where k.id = :id")
    Optional<KycCase> findByIdForUpdate(@Param("id") UUID id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select k from KycCase k where k.user.id = :userId")
    Optional<KycCase> findByUserIdForUpdate(@Param("userId") UUID userId);
}
