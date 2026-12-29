package com.xinxi.ecom.order.client;

import java.util.List;

/**
 * Authoritative totals of promotion-service POST /api/v1/promotions/calculate.
 */
public record CalculationResultDto(List<CalculatedLineDto> items, long subtotalCents, long promotionDiscountCents,
        long couponDiscountCents, long discountTotalCents, long payableCents, String currency,
        AppliedPromotionDto appliedPromotion, AppliedCouponDto appliedCoupon) {
}
