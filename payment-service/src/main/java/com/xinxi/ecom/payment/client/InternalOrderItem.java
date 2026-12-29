package com.xinxi.ecom.payment.client;

import java.util.UUID;

public record InternalOrderItem(UUID skuId, int quantity) {
}
