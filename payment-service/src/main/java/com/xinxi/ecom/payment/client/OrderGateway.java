package com.xinxi.ecom.payment.client;

import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import java.util.UUID;
import org.springframework.stereotype.Service;

/**
 * The single synchronous dependency of payment-service: the order verification before a payment is
 * created, wrapped in a Resilience4j circuit breaker.
 */
@Service
public class OrderGateway {

    private final OrderClient orderClient;

    public OrderGateway(OrderClient orderClient) {
        this.orderClient = orderClient;
    }

    @CircuitBreaker(name = "order-service", fallbackMethod = "orderFallback")
    public InternalOrderDto order(UUID orderId) {
        return orderClient.order(orderId);
    }

    private InternalOrderDto orderFallback(UUID orderId, Throwable throwable) {
        throw DownstreamCalls.map("order-service", throwable);
    }
}
