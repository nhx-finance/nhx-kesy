package com.javaguy.nhx.repository;

import com.javaguy.nhx.model.entity.WalletChallenge;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface WalletChallengeRepository extends JpaRepository<WalletChallenge, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select c from WalletChallenge c where c.id = :id")
    Optional<WalletChallenge> findByIdForUpdate(@Param("id") UUID id);

    @Query("select count(c) from WalletChallenge c where c.user.id = :userId and c.createdAt > :since")
    long countByUserIdAndCreatedAtAfter(@Param("userId") UUID userId, @Param("since") Instant since);
}
