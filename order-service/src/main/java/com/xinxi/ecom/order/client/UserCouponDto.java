package com.xinxi.ecom.order.client;

import java.time.Instant;
import java.util.UUID;

/**
 * Answer of promotion-service POST /api/v1/promotions/coupons/reserve.
 */
public record UserCouponDto(UUID id, UUID templateId, String code, String name, String type, Long thresholdCents,
        Long discountCents, Integer discountPercent, UUID userId, String status, UUID orderId, Instant claimedAt,
        Instant reservedAt, Instant usedAt, Instant expiresAt) {
}
