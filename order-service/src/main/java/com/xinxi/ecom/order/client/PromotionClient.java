package com.xinxi.ecom.order.client;

import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

@FeignClient(name = "promotion-service", url = "${ecom.clients.promotion-service.url}")
public interface PromotionClient {

    @PostMapping("/api/v1/promotions/calculate")
    CalculationResultDto calculate(@RequestBody CalculationRequest request);

    @PostMapping("/api/v1/promotions/coupons/reserve")
    UserCouponDto reserve(@RequestBody CouponOrderRequest request);

    @PostMapping("/api/v1/promotions/coupons/release")
    void release(@RequestBody CouponOrderRequest request);
}
