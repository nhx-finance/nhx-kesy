package com.javaguy.nhx.repository;

import com.javaguy.nhx.model.entity.Mint;
import com.javaguy.nhx.model.entity.User;
import com.javaguy.nhx.model.enums.MintStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MintRepository extends JpaRepository<Mint, UUID> {
    Optional<Mint> findByPaymentReference(String paymentReference);

    Optional<Mint> findByProviderReceipt(String providerReceipt);

    Optional<Mint> findByUserIdAndClientIdempotencyKey(UUID userId, String clientIdempotencyKey);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select m from Mint m where m.id = :id")
    Optional<Mint> findByIdForUpdate(@Param("id") UUID id);

    // For legacy AdminService and AdminMintController list
    @Override
    @EntityGraph(attributePaths = {"user", "wallet"})
    Page<Mint> findAll(Pageable pageable);

    @EntityGraph(attributePaths = {"user", "wallet"})
    Page<Mint> findByStatus(MintStatus status, Pageable pageable);

    Page<Mint> findByUserId(UUID userId, Pageable pageable);
    Optional<Mint> findByUserIdAndId(UUID userId, UUID id);

    // For UserService
    List<Mint> findByUser(User user);
    List<Mint> findByUser(User user, Pageable pageable);

    List<Mint> findByStatusAndPaymentExpiresAtBefore(MintStatus status, Instant now, Pageable pageable);
}
