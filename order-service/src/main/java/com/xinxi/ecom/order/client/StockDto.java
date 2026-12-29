package com.xinxi.ecom.order.client;

import java.time.Instant;
import java.util.UUID;

/**
 * Answer of inventory-service POST /api/v1/inventory/skus:batch.
 */
public record StockDto(UUID skuId, int availableQty, int reservedQty, boolean inStock, Instant updatedAt) {
}
