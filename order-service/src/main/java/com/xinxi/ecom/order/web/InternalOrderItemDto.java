package com.xinxi.ecom.order.web;

import java.util.UUID;

public record InternalOrderItemDto(UUID skuId, int quantity) {
}
