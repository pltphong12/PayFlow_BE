package com.payflow.transaction.repository;

import com.payflow.transaction.entity.TransactionStatus;
import com.payflow.transaction.entity.TransferTransaction;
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

public interface TransferTransactionRepository extends JpaRepository<TransferTransaction, UUID> {

    Optional<TransferTransaction> findByIdempotencyKey(String idempotencyKey);

    @Query("""
        select t from TransferTransaction t
        where t.status in :statuses
          and (t.qrRecoveryAfter is null or t.qrRecoveryAfter <= :now)
        order by t.createdAt
        """)
    List<TransferTransaction> findRecoverable(
        @Param("statuses") Collection<TransactionStatus> statuses,
        @Param("now") Instant now,
        Pageable page
    );

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from TransferTransaction t where t.id = :id")
    Optional<TransferTransaction> findForUpdate(@Param("id") UUID id);
}
