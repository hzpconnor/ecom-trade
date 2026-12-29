package com.xinxi.ecom.cart.cart;

import java.time.Instant;
import java.util.UUID;

public record CartItemDto(UUID skuId, int quantity, Instant addedAt) {
}
