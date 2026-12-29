package com.xinxi.ecom.order.order;

import com.xinxi.ecom.commons.model.Address;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Everything the creation flow collected before the order is persisted.
 */
public record NewOrder(UUID orderId, UUID userId, String couponCode, String remark, Address address,
        List<NewOrderLine> lines, long itemsTotalCents, long promotionDiscountCents, long couponDiscountCents,
        long discountTotalCents, long payableCents, String currency, Instant expiresAt) {

    public record NewOrderLine(UUID skuId, UUID productId, String productTitle, String skuCode,
            Map<String, String> specs, String imageUrl, long unitPriceCents, int quantity, long lineDiscountCents,
            long linePayableCents) {
    }
}
