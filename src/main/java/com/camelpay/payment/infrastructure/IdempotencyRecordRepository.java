package com.camelpay.payment.infrastructure;

import com.camelpay.payment.domain.IdempotencyRecord;
import com.camelpay.payment.domain.TransactionType;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;
import java.util.UUID;

public interface IdempotencyRecordRepository extends JpaRepository<IdempotencyRecord, UUID> {
    Optional<IdempotencyRecord> findByMerchantIdAndOperationTypeAndIdempotencyKey(
            UUID merchantId, TransactionType operationType, String idempotencyKey);
}
