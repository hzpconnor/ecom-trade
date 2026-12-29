package com.xinxi.ecom.order.web;

import com.xinxi.ecom.order.service.OrderQueryService;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Unauthenticated service to service endpoint used by payment-service; never routed by the gateway.
 */
@RestController
@RequestMapping("/internal/v1/orders")
public class InternalOrderController {

    private final OrderQueryService queries;

    public InternalOrderController(OrderQueryService queries) {
        this.queries = queries;
    }

    @GetMapping("/{orderId}")
    public InternalOrderDto get(@PathVariable UUID orderId) {
        return queries.getInternal(orderId);
    }
}
