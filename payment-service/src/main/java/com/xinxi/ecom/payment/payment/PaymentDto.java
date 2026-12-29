package com.xinxi.ecom.payment.payment;

import java.time.Instant;
import java.util.UUID;

public record PaymentDto(UUID paymentId, UUID orderId, UUID userId, long amountCents, String currency,
        PaymentMethod method, PaymentStatus status, int attemptNo, String cashierPath, Instant expiresAt,
        Instant completedAt, Instant createdAt) {

    public static PaymentDto from(Payment payment) {
        return new PaymentDto(payment.getId(), payment.getOrderId(), payment.getUserId(), payment.getAmountCents(),
                payment.getCurrency(), payment.getMethod(), payment.getStatus(), payment.getAttemptNo(),
                "/pay/" + payment.getId(), payment.getExpiresAt(), payment.getCompletedAt(),
                payment.getCreatedAt());
    }
}
