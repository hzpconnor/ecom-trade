package com.xinxi.ecom.order.client;

import java.util.UUID;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

@FeignClient(name = "user-service", url = "${ecom.clients.user-service.url}")
public interface UserClient {

    @GetMapping("/internal/v1/users/{userId}/addresses/{addressId}")
    AddressDto address(@PathVariable("userId") UUID userId, @PathVariable("addressId") UUID addressId);
}
