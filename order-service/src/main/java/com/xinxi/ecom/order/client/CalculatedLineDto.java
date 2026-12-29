package com.xinxi.ecom.order.client;

import java.util.UUID;

public record CalculatedLineDto(UUID skuId, int quantity, long unitPriceCents, long lineTotalCents,
        long lineDiscountCents, long linePayableCents) {
}
