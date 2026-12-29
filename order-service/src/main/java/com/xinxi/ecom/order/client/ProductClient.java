package com.xinxi.ecom.order.client;

import java.util.List;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

@FeignClient(name = "product-service", url = "${ecom.clients.product-service.url}")
public interface ProductClient {

    @PostMapping("/api/v1/products/summaries")
    List<SkuSummaryDto> summaries(@RequestBody SkuIdsRequest request);
}
