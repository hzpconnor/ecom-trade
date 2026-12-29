package com.xinxi.ecom.order.client;

import java.util.Map;
import java.util.UUID;

/**
 * Answer of product-service POST /api/v1/products/summaries.
 */
public record SkuSummaryDto(UUID skuId, UUID productId, String productTitle, String skuCode,
        Map<String, String> specs, String imageUrl, String productStatus, String skuStatus) {
}
