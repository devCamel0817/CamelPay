package com.camelpay.payment.infrastructure;

import com.camelpay.payment.domain.Payment;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {
    @Query("select p.id from Payment p where p.orderId = :orderId")
    Optional<UUID> findIdByOrderId(@Param("orderId") UUID orderId);

    // 승인·취소 접수와 결과 확정은 Payment 행 잠금으로 직렬화한다. 잠금 순서의 시작점이다.
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findByIdForUpdate(@Param("id") UUID id);
}
