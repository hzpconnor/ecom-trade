package com.xinxi.ecom.payment.payment;

import java.util.UUID;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

public interface RefundRepository extends JpaRepository<Refund, UUID> {

    boolean existsByPaymentId(UUID paymentId);

    Page<Refund> findByOrderId(UUID orderId, Pageable pageable);
}
