package com.javaguy.nhx.repository;

import com.javaguy.nhx.model.entity.Otp;
import com.javaguy.nhx.model.enums.OtpPurpose;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

@Repository
public interface OtpRepository extends JpaRepository<Otp, UUID> {

    Optional<Otp> findTopByEmailAndPurposeOrderByCreatedAtDesc(String email, OtpPurpose purpose);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<Otp> findTopByEmailAndPurposeAndUsedFalseOrderByCreatedAtDesc(String email, OtpPurpose purpose);

    long countByEmailAndPurposeAndCreatedAtAfter(String email, OtpPurpose purpose, Instant after);

    @Modifying
    @Query("update Otp o set o.used = true, o.usedAt = :now where o.email = :email and o.purpose = :purpose and o.used = false")
    int markUnusedAsUsed(@Param("email") String email, @Param("purpose") OtpPurpose purpose, @Param("now") Instant now);
}
