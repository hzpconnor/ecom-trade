package com.xinxi.ecom.order.web;

import com.xinxi.ecom.order.order.OrderStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

public record OrderSummaryDto(UUID orderId, String orderNo, UUID userId, OrderStatus status,
        List<OrderItemDto> items, long itemsTotalCents, long promotionDiscountCents, long couponDiscountCents,
        long discountTotalCents, long payableCents, String currency, String couponCode, Instant expiresAt,
        Instant createdAt) {
}
