package com.xinxi.ecom.order.web;

import com.xinxi.ecom.order.order.OrderStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Answer of GET /internal/v1/orders/{orderId}; payment-service verifies status, amount, owner and
 * expiresAt.
 */
public record InternalOrderDto(UUID orderId, String orderNo, UUID userId, OrderStatus status, long payableCents,
        String currency, Instant expiresAt, UUID paymentId, List<InternalOrderItemDto> items) {
}
