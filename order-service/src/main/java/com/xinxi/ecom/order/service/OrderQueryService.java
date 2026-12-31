package com.xinxi.ecom.order.service;

import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.PageResponse;
import com.xinxi.ecom.order.order.Order;
import com.xinxi.ecom.order.order.OrderItem;
import com.xinxi.ecom.order.order.OrderItemRepository;
import com.xinxi.ecom.order.order.OrderMapper;
import com.xinxi.ecom.order.order.OrderRepository;
import com.xinxi.ecom.order.order.OrderStatus;
import com.xinxi.ecom.order.order.OrderStatusHistory;
import com.xinxi.ecom.order.order.OrderStatusHistoryRepository;
import com.xinxi.ecom.order.web.InternalOrderDto;
import com.xinxi.ecom.order.web.InternalOrderItemDto;
import com.xinxi.ecom.order.web.OrderDetailDto;
import com.xinxi.ecom.order.web.OrderItemDto;
import com.xinxi.ecom.order.web.OrderStatsDto;
import com.xinxi.ecom.order.web.OrderSummaryDto;
import com.xinxi.ecom.order.web.RequestSupport;
import jakarta.persistence.criteria.Predicate;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Read side of the orders.
 */
@Service
public class OrderQueryService {

    private static final Set<String> SORT_FIELDS =
            Set.of("createdAt", "updatedAt", "expiresAt", "payableCents", "orderNo", "status");
    private static final Sort DEFAULT_SORT = Sort.by(Sort.Direction.DESC, "createdAt");
    private static final String REVENUE_STATUSES = "'PAID','SHIPPED','COMPLETED'";

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final JdbcTemplate jdbcTemplate;

    public OrderQueryService(OrderRepository orderRepository, OrderItemRepository orderItemRepository,
            OrderStatusHistoryRepository historyRepository, JdbcTemplate jdbcTemplate) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.historyRepository = historyRepository;
        this.jdbcTemplate = jdbcTemplate;
    }

    @Transactional(readOnly = true)
    public OrderDetailDto getDetail(UUID orderId) {
        Order order = orderRepository.findById(orderId).orElseThrow(() -> notFound(orderId));
        return toDetail(order);
    }

    /**
     * A customer only sees own orders; a foreign order is reported as not found.
     */
    @Transactional(readOnly = true)
    public OrderDetailDto getForUser(UUID userId, UUID orderId) {
        Order order = orderRepository.findById(orderId).orElseThrow(() -> notFound(orderId));
        if (!order.getUserId().equals(userId)) {
            throw notFound(orderId);
        }
        return toDetail(order);
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderSummaryDto> listMine(UUID userId, OrderStatus status, int page, int size, String sort) {
        Specification<Order> specification = (root, query, criteriaBuilder) -> {
            List<Predicate> predicates = new ArrayList<>();
            predicates.add(criteriaBuilder.equal(root.get("userId"), userId));
            if (status != null) {
                predicates.add(criteriaBuilder.equal(root.get("status"), status));
            }
            return criteriaBuilder.and(predicates.toArray(new Predicate[0]));
        };
        return page(specification, page, size, sort);
    }

    @Transactional(readOnly = true)
    public PageResponse<OrderSummaryDto> listAdmin(OrderStatus status, UUID userId, String orderNo, Instant from,
            Instant to, int page, int size, String sort) {
        Specification<Order> specification = (root, query, criteriaBuilder) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (status != null) {
                predicates.add(criteriaBuilder.equal(root.get("status"), status));
            }
            if (userId != null) {
                predicates.add(criteriaBuilder.equal(root.get("userId"), userId));
            }
            if (orderNo != null && !orderNo.isBlank()) {
                predicates.add(criteriaBuilder.equal(root.get("orderNo"), orderNo.trim()));
            }
            if (from != null) {
                predicates.add(criteriaBuilder.greaterThanOrEqualTo(root.<Instant>get("createdAt"), from));
            }
            if (to != null) {
                predicates.add(criteriaBuilder.lessThanOrEqualTo(root.<Instant>get("createdAt"), to));
            }
            return criteriaBuilder.and(predicates.toArray(new Predicate[0]));
        };
        return page(specification, page, size, sort);
    }

    @Transactional(readOnly = true)
    public OrderStatsDto stats() {
        long total = jdbcTemplate.queryForObject("select count(*) from orders", Long.class);
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (OrderStatus status : OrderStatus.values()) {
            byStatus.put(status.name(), 0L);
        }
        RowCallbackHandler handler = rs -> byStatus.put(rs.getString("status"), rs.getLong("total"));
        jdbcTemplate.query("select status, count(*) as total from orders group by status", handler);
        long revenue = jdbcTemplate.queryForObject(
                "select coalesce(sum(payable_cents), 0) from orders where status in (" + REVENUE_STATUSES + ")",
                Long.class);
        return new OrderStatsDto(total, byStatus, revenue, "CNY");
    }

    @Transactional(readOnly = true)
    public InternalOrderDto getInternal(UUID orderId) {
        Order order = orderRepository.findById(orderId).orElseThrow(() -> notFound(orderId));
        List<InternalOrderItemDto> items = orderItemRepository.findByOrderId(orderId).stream()
                .map(item -> new InternalOrderItemDto(item.getSkuId(), item.getQuantity()))
                .toList();
        return new InternalOrderDto(order.getId(), order.getOrderNo(), order.getUserId(), order.getStatus(),
                order.getPayableCents(), order.getCurrency(), order.getExpiresAt(), order.getPaymentId(), items);
    }

    public static ApiException notFound(UUID orderId) {
        return ApiException.notFound("ORDER_NOT_FOUND", "Order " + orderId + " does not exist");
    }

    private PageResponse<OrderSummaryDto> page(Specification<Order> specification, int page, int size, String sort) {
        Pageable pageable = PageRequest.of(page, size, RequestSupport.sort(sort, SORT_FIELDS, DEFAULT_SORT));
        Page<Order> result = orderRepository.findAll(specification, pageable);
        List<UUID> orderIds = result.getContent().stream().map(Order::getId).toList();
        Map<UUID, List<OrderItemDto>> items = orderItemRepository.findByOrderIdIn(orderIds).stream()
                .collect(Collectors.groupingBy(OrderItem::getOrderId,
                        Collectors.mapping(OrderMapper::toDto, Collectors.toList())));
        List<OrderSummaryDto> summaries = result.getContent().stream()
                .map(order -> OrderMapper.toSummary(order, items.getOrDefault(order.getId(), List.of())))
                .toList();
        return PageResponse.of(summaries, page, result.getSize(), result.getTotalElements());
    }

    /**
     * Loads the items and the status history of one order and maps them. Must be called inside a
     * transaction when the order is still managed.
     */
    public OrderDetailDto toDetail(Order order) {
        List<OrderItem> items = orderItemRepository.findByOrderId(order.getId());
        List<OrderStatusHistory> history = historyRepository.findByOrderIdOrderByCreatedAtAsc(order.getId());
        return OrderMapper.toDetail(order, OrderMapper.toItemDtos(items), OrderMapper.toHistoryDtos(history));
    }
}
