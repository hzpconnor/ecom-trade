package com.xinxi.ecom.order.service;

import com.xinxi.ecom.order.order.OrderRepository;
import com.xinxi.ecom.order.order.OrderStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Cancels unpaid orders 30 minutes after creation (ecom-contracts/domain.md). Every order is
 * expired in its own transaction, so one failure never blocks the others.
 */
@Component
public class OrderExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(OrderExpiryScheduler.class);
    private static final List<OrderStatus> EXPIRABLE = List.of(OrderStatus.PENDING, OrderStatus.AWAITING_PAYMENT);
    private static final int BATCH_SIZE = 100;

    private final OrderRepository orderRepository;
    private final OrderLifecycleService lifecycleService;

    public OrderExpiryScheduler(OrderRepository orderRepository, OrderLifecycleService lifecycleService) {
        this.orderRepository = orderRepository;
        this.lifecycleService = lifecycleService;
    }

    @Scheduled(fixedDelayString = "${ecom.order.expiry-interval-ms:30000}")
    public void expireOverdueOrders() {
        List<UUID> overdue = orderRepository.findExpiredIds(EXPIRABLE, Instant.now(), PageRequest.of(0, BATCH_SIZE));
        for (UUID orderId : overdue) {
            try {
                lifecycleService.expire(orderId);
            } catch (RuntimeException e) {
                log.error("Order {} could not be expired", orderId, e);
            }
        }
    }
}
