package com.xinxi.ecom.order.client;

import java.util.List;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

@FeignClient(name = "pricing-service", url = "${ecom.clients.pricing-service.url}")
public interface PricingClient {

    @PostMapping("/api/v1/prices/skus:batch")
    List<PriceDto> prices(@RequestBody SkuIdsRequest request);
}
