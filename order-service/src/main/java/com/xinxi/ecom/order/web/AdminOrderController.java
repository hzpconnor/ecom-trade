package com.xinxi.ecom.order.web;

import com.xinxi.ecom.commons.web.PageResponse;
import com.xinxi.ecom.order.order.OrderStatus;
import com.xinxi.ecom.order.service.OrderLifecycleService;
import com.xinxi.ecom.order.service.OrderQueryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Instant;
import java.util.UUID;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/orders")
@Validated
public class AdminOrderController {

    private final OrderQueryService queries;
    private final OrderLifecycleService lifecycle;

    public AdminOrderController(OrderQueryService queries, OrderLifecycleService lifecycle) {
        this.queries = queries;
        this.lifecycle = lifecycle;
    }

    @GetMapping
    public PageResponse<OrderSummaryDto> list(@RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) OrderStatus status,
            @RequestParam(required = false) UUID userId,
            @RequestParam(required = false) String orderNo,
            @RequestParam(required = false) Instant from,
            @RequestParam(required = false) Instant to) {
        return queries.listAdmin(status, userId, orderNo, from, to, page, size, sort);
    }

    @GetMapping("/summary")
    public OrderStatsDto summary() {
        return queries.stats();
    }

    @GetMapping("/{orderId}")
    public OrderDetailDto get(@PathVariable UUID orderId) {
        return queries.getDetail(orderId);
    }

    @PostMapping("/{orderId}/refund")
    public OrderDetailDto refund(@PathVariable UUID orderId, @Valid @RequestBody RefundOrderRequest request) {
        return lifecycle.refundByAdmin(orderId, request.reason());
    }
}
