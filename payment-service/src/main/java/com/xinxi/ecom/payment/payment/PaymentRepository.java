package com.xinxi.ecom.payment.payment;

import jakarta.persistence.LockModeType;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface PaymentRepository extends JpaRepository<Payment, UUID>, JpaSpecificationExecutor<Payment> {

    Optional<Payment> findByOrderIdAndStatus(UUID orderId, PaymentStatus status);

    List<Payment> findByOrderIdOrderByAttemptNoDesc(UUID orderId);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select p from Payment p where p.id = :id")
    Optional<Payment> findByIdForUpdate(@Param("id") UUID id);

    @Query("select coalesce(max(p.attemptNo), 0) from Payment p where p.orderId = :orderId")
    int findMaxAttemptNo(@Param("orderId") UUID orderId);

    @Query("select p.id from Payment p where p.status = :status and p.expiresAt < :now order by p.expiresAt")
    List<UUID> findExpiredIds(@Param("status") PaymentStatus status, @Param("now") Instant now, Pageable pageable);
}
