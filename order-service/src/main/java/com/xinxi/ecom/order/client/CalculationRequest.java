package com.xinxi.ecom.order.client;

import java.util.List;

public record CalculationRequest(List<CalculationItemDto> items, String couponCode) {
}
