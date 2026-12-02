package com.camelpay.payment.infrastructure;

import com.camelpay.payment.domain.PaymentTransaction;
import com.camelpay.payment.domain.TransactionStatus;
import com.camelpay.payment.domain.TransactionType;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, UUID> {
    List<PaymentTransaction> findByPaymentIdOrderByRequestedAtAsc(UUID paymentId);

    Optional<PaymentTransaction> findByPaymentIdAndStatusIn(UUID paymentId, Collection<TransactionStatus> statuses);

    Optional<PaymentTransaction> findByPaymentIdAndTypeAndStatus(UUID paymentId, TransactionType type,
                                                                 TransactionStatus status);

    // 결과 확정은 Payment를 잠근 뒤 작업을 잠근다. 잠금 순서는 Payment → PaymentTransaction → outbox다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from PaymentTransaction t where t.id = :id")
    Optional<PaymentTransaction> findByIdForUpdate(@Param("id") UUID id);

    // 비종단 작업은 Payment마다 최대 하나이므로 단건으로 조회한다. DB 부분 유일 인덱스가 이를 보장한다.
    default Optional<PaymentTransaction> findActiveByPaymentId(UUID paymentId) {
        return findByPaymentIdAndStatusIn(paymentId, TransactionStatus.nonTerminal());
    }

    // 성공한 승인은 Payment마다 최대 하나다. DB 부분 유일 인덱스가 이를 보장한다.
    default Optional<PaymentTransaction> findSucceededApprovalByPaymentId(UUID paymentId) {
        return findByPaymentIdAndTypeAndStatus(paymentId, TransactionType.APPROVAL, TransactionStatus.SUCCEEDED);
    }
}
