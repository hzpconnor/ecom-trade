package com.xinxi.ecom.order.web;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

public record CreateOrderRequest(
        @NotEmpty @Size(max = 50) @Valid List<CreateOrderItem> items,
        @NotNull UUID addressId,
        @Size(max = 32) String couponCode,
        @Size(max = 200) String remark) {

    public record CreateOrderItem(@NotNull UUID skuId, @Min(1) @Max(99) int quantity) {
    }
}
