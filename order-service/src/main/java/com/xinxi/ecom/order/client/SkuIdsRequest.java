package com.xinxi.ecom.order.client;

import java.util.List;
import java.util.UUID;

public record SkuIdsRequest(List<UUID> skuIds) {
}
