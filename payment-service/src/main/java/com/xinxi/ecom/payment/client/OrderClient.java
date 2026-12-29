package com.xinxi.ecom.payment.client;

import java.util.UUID;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(name = "order-service", url = "${ecom.clients.order-service.url}")
public interface OrderClient {

    @GetMapping("/internal/v1/orders/{orderId}")
    InternalOrderDto order(@PathVariable("orderId") UUID orderId);
}
