package com.xinxi.ecom.order.client;

import java.util.UUID;

/**
 * One line of the promotion-service calculation request. The SKU summary of product-service carries
 * no category, so {@code categoryId} is always null here.
 */
public record CalculationItemDto(UUID skuId, UUID categoryId, int quantity, long unitPriceCents) {
}
