package com.xinxi.ecom.order.web;

import com.xinxi.ecom.commons.security.CurrentUser;
import com.xinxi.ecom.commons.web.PageResponse;
import com.xinxi.ecom.order.order.OrderStatus;
import com.xinxi.ecom.order.service.OrderLifecycleService;
import com.xinxi.ecom.order.service.OrderQueryService;
import com.xinxi.ecom.order.service.OrderService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/orders")
@Validated
public class OrderController {

    private final OrderService orderService;
    private final OrderQueryService queries;
    private final OrderLifecycleService lifecycle;

    public OrderController(OrderService orderService, OrderQueryService queries,
            OrderLifecycleService lifecycle) {
        this.orderService = orderService;
        this.queries = queries;
        this.lifecycle = lifecycle;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public OrderDetailDto create(@RequestHeader("Idempotency-Key") String idempotencyKey,
            @Valid @RequestBody CreateOrderRequest request) {
        return orderService.create(CurrentUser.requiredUserId(), idempotencyKey, request);
    }

    @GetMapping
    public PageResponse<OrderSummaryDto> listMine(@RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) OrderStatus status) {
        return queries.listMine(CurrentUser.requiredUserId(), status, page, size, sort);
    }

    @GetMapping("/{orderId}")
    public OrderDetailDto get(@PathVariable UUID orderId) {
        return queries.getForUser(CurrentUser.requiredUserId(), orderId);
    }

    @PostMapping("/{orderId}/cancel")
    public OrderDetailDto cancel(@PathVariable UUID orderId,
            @Valid @RequestBody(required = false) CancelOrderRequest request) {
        String reason = request == null ? null : request.reason();
        return lifecycle.cancelByUser(CurrentUser.requiredUserId(), orderId, reason);
    }
}
