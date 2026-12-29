package com.xinxi.ecom.cart.cart;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;

/**
 * Value of one field of the Redis hash {@code ecom:cart:{userId}}:
 * {@code {"quantity":2,"addedAt":"2026-12-29T12:00:00Z"}}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record CartEntry(int quantity, Instant addedAt) {
}
