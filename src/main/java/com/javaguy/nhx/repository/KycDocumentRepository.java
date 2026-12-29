package com.javaguy.nhx.repository;

import com.javaguy.nhx.model.entity.KycDocument;
import com.javaguy.nhx.model.enums.KycStatus;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface KycDocumentRepository extends JpaRepository<KycDocument, UUID> {
    List<KycDocument> findByUserId(UUID userId);

    long countByKycCaseId(UUID kycCaseId);

    @Query("select d from KycDocument d where d.kycCase.id = :caseId and d.current = true")
    Optional<KycDocument> findCurrentByCaseId(@Param("caseId") UUID caseId);

    @Query(value = """
            select d from KycDocument d
            join fetch d.kycCase c
            join fetch d.user u
            where d.current = true and c.status = :status
            """,
            countQuery = """
                    select count(d) from KycDocument d
                    where d.current = true and d.kycCase.status = :status
                    """)
    Page<KycDocument> findCurrentByCaseStatus(@Param("status") KycStatus status, Pageable pageable);

    @Query(value = """
            select d from KycDocument d
            join fetch d.kycCase c
            join fetch d.user u
            where d.current = true
            """,
            countQuery = "select count(d) from KycDocument d where d.current = true")
    Page<KycDocument> findAllCurrent(Pageable pageable);
}
