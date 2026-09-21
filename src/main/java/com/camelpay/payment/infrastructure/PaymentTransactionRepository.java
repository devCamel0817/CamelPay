package com.camelpay.payment.infrastructure;

import com.camelpay.payment.domain.PaymentTransaction;
import com.camelpay.payment.domain.TransactionStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentTransactionRepository extends JpaRepository<PaymentTransaction, UUID> {
    List<PaymentTransaction> findByPaymentIdOrderByRequestedAtAsc(UUID paymentId);

    Optional<PaymentTransaction> findByPaymentIdAndStatusIn(UUID paymentId, Collection<TransactionStatus> statuses);

    // 비종단 작업은 Payment마다 최대 하나이므로 단건으로 조회한다. DB 부분 유일 인덱스가 이를 보장한다.
    default Optional<PaymentTransaction> findActiveByPaymentId(UUID paymentId) {
        return findByPaymentIdAndStatusIn(paymentId, TransactionStatus.nonTerminal());
    }
}
