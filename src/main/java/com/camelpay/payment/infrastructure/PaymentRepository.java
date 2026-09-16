package com.camelpay.payment.infrastructure;

import com.camelpay.payment.domain.Payment;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;
import java.util.UUID;

public interface PaymentRepository extends JpaRepository<Payment, UUID> {
    @Query("select p.id from Payment p where p.orderId = :orderId")
    Optional<UUID> findIdByOrderId(@Param("orderId") UUID orderId);
}
