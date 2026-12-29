package com.xinxi.ecom.cart.cart;

import java.time.Instant;
import java.util.List;

/**
 * Cart as returned by every endpoint. {@code updatedAt} is the newest {@code addedAt} and is
 * absent while the cart is empty.
 */
public record CartDto(List<CartItemDto> items, int itemCount, Instant updatedAt) {
}
