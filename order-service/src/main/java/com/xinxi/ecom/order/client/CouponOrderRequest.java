package com.xinxi.ecom.order.client;

import java.util.UUID;

public record CouponOrderRequest(String code, UUID orderId) {
}
