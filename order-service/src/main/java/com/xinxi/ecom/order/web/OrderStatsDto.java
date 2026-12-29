package com.xinxi.ecom.order.web;

import java.util.Map;

public record OrderStatsDto(long total, Map<String, Long> byStatus, long revenueCents, String currency) {
}
