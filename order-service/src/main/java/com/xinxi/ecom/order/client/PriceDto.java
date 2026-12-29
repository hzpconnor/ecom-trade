package com.xinxi.ecom.order.client;

import java.time.Instant;
import java.util.UUID;

/**
 * Answer of pricing-service POST /api/v1/prices/skus:batch.
 */
public record PriceDto(UUID skuId, long priceCents, String currency, Instant updatedAt) {
}
