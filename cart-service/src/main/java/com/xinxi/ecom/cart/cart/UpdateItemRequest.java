package com.xinxi.ecom.cart.cart;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;

public record UpdateItemRequest(@Min(1) @Max(99) int quantity) {
}
