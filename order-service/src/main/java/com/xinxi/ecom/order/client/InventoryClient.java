package com.xinxi.ecom.order.client;

import java.util.List;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

@FeignClient(name = "inventory-service", url = "${ecom.clients.inventory-service.url}")
public interface InventoryClient {

    @PostMapping("/api/v1/inventory/skus:batch")
    List<StockDto> stocks(@RequestBody SkuIdsRequest request);
}
