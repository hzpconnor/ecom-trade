package com.xinxi.ecom.order.web;

import com.xinxi.ecom.order.order.OrderStatus;
import java.time.Instant;

public record OrderStatusHistoryDto(OrderStatus fromStatus, OrderStatus toStatus, String reason,
        Instant createdAt) {
}
