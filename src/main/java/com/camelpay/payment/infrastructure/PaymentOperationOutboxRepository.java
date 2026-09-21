package com.camelpay.payment.infrastructure;

import com.camelpay.payment.domain.PaymentOperationOutbox;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentOperationOutboxRepository extends JpaRepository<PaymentOperationOutbox, UUID> {
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from PaymentOperationOutbox o where o.transactionId = :transactionId")
    Optional<PaymentOperationOutbox> findByIdForUpdate(@Param("transactionId") UUID transactionId);

    // 다른 작업자가 이미 쥔 행은 건너뛴다. 유효한 lease가 있는 행도 가져가지 않는다.
    @Query(value = """
            select transaction_id from payment_operation_outbox
            where stage <> 'DONE'
              and next_attempt_at <= :now
              and (lease_expires_at is null or lease_expires_at <= :now)
            order by next_attempt_at
            limit :limit
            for update skip locked
            """, nativeQuery = true)
    List<UUID> findDueForUpdateSkipLocked(@Param("now") Instant now, @Param("limit") int limit);
}
