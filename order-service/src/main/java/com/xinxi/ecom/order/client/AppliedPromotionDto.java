package com.xinxi.ecom.order.client;

import java.util.UUID;

public record AppliedPromotionDto(UUID promotionId, String name, String type, long discountCents) {
}
