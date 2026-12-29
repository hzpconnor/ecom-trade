package com.xinxi.ecom.payment.payment;

import java.time.Instant;
import java.util.UUID;

public record RefundDto(UUID refundId, UUID paymentId, UUID orderId, UUID userId, long amountCents, String reason,
        RefundStatus status, Instant createdAt, Instant completedAt) {

    public static RefundDto from(Refund refund) {
        return new RefundDto(refund.getId(), refund.getPaymentId(), refund.getOrderId(), refund.getUserId(),
                refund.getAmountCents(), refund.getReason(), refund.getStatus(), refund.getCreatedAt(),
                refund.getCompletedAt());
    }
}
