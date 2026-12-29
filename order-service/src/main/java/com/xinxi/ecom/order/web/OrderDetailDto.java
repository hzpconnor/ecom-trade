package com.xinxi.ecom.order.web;

import com.xinxi.ecom.commons.model.Address;
import com.xinxi.ecom.order.order.OrderStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Flat representation of the OrderDetail schema (allOf OrderSummary plus the detail fields).
 */
public record OrderDetailDto(UUID orderId, String orderNo, UUID userId, OrderStatus status,
        List<OrderItemDto> items, long itemsTotalCents, long promotionDiscountCents, long couponDiscountCents,
        long discountTotalCents, long payableCents, String currency, String couponCode, Instant expiresAt,
        Instant createdAt, UUID paymentId, Address shippingAddress, String remark, String cancelReason,
        Instant paidAt, Instant shippedAt, Instant completedAt, Instant cancelledAt, Instant refundedAt,
        Instant updatedAt, List<OrderStatusHistoryDto> statusHistory) {
}
