package com.xinxi.ecom.order.web;

import java.util.Map;
import java.util.UUID;

public record OrderItemDto(UUID skuId, UUID productId, String productTitle, String skuCode, Map<String, String> specs,
        String imageUrl, long unitPriceCents, int quantity, long lineDiscountCents, long linePayableCents) {
}
