package com.xinxi.ecom.payment.client;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * Answer of order-service GET /internal/v1/orders/{orderId}.
 */
public record InternalOrderDto(UUID orderId, String orderNo, UUID userId, String status, long payableCents,
        String currency, Instant expiresAt, UUID paymentId, List<InternalOrderItem> items) {
}
