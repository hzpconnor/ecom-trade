package com.xinxi.ecom.order.service;

import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.OutboxService;
import com.xinxi.ecom.order.order.NewOrder;
import com.xinxi.ecom.order.order.Order;
import com.xinxi.ecom.order.order.OrderItem;
import com.xinxi.ecom.order.order.OrderItemRepository;
import com.xinxi.ecom.order.order.OrderMapper;
import com.xinxi.ecom.order.order.OrderRepository;
import com.xinxi.ecom.order.order.OrderStatus;
import com.xinxi.ecom.order.order.OrderStatusHistory;
import com.xinxi.ecom.order.order.OrderStatusHistoryRepository;
import com.xinxi.ecom.order.web.OrderDetailDto;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Writes an order, its items, the first status history row and the outbox row of
 * {@code order.created} in one transaction, together with the idempotency key.
 */
@Service
public class OrderWriter {

    private static final String ORDER_NO_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
    private static final DateTimeFormatter ORDER_NO_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private final SecureRandom random = new SecureRandom();
    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final IdempotencyKeys idempotencyKeys;
    private final OutboxService outboxService;

    public OrderWriter(OrderRepository orderRepository, OrderItemRepository orderItemRepository,
            OrderStatusHistoryRepository historyRepository, IdempotencyKeys idempotencyKeys,
            OutboxService outboxService) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.historyRepository = historyRepository;
        this.idempotencyKeys = idempotencyKeys;
        this.outboxService = outboxService;
    }

    /**
     * @return the persisted order, or null when the user already used the idempotency key
     */
    @Transactional
    public OrderDetailDto persist(UUID userId, String idempotencyKey, NewOrder newOrder) {
        if (!idempotencyKeys.insert(userId, idempotencyKey, newOrder.orderId())) {
            return null;
        }
        Instant now = Instant.now();
        Order order = new Order();
        order.setId(newOrder.orderId());
        order.setOrderNo(nextOrderNo(now));
        order.setUserId(userId);
        order.setStatus(OrderStatus.PENDING);
        order.setItemsTotalCents(newOrder.itemsTotalCents());
        order.setPromotionDiscountCents(newOrder.promotionDiscountCents());
        order.setCouponDiscountCents(newOrder.couponDiscountCents());
        order.setDiscountTotalCents(newOrder.discountTotalCents());
        order.setPayableCents(newOrder.payableCents());
        order.setCurrency(newOrder.currency());
        order.setCouponCode(newOrder.couponCode());
        order.setShippingAddressJson(OrderMapper.addressJson(newOrder.address()));
        order.setRemark(newOrder.remark());
        order.setExpiresAt(newOrder.expiresAt());
        order.setCreatedAt(now);
        order.setUpdatedAt(now);
        orderRepository.save(order);

        List<OrderItem> items = newOrder.lines().stream().map(line -> toEntity(newOrder.orderId(), line)).toList();
        orderItemRepository.saveAll(items);

        OrderStatusHistory history = new OrderStatusHistory(UUID.randomUUID(), order.getId(), null,
                OrderStatus.PENDING, EventTypes.ORDER_CREATED, now);
        historyRepository.save(history);

        outboxService.enqueue(Topics.ORDER, EventTypes.ORDER_CREATED, order.getId(),
                new Events.OrderCreated(order.getId(), order.getOrderNo(), userId, OrderMapper.toEventItems(items),
                        order.getItemsTotalCents(), order.getDiscountTotalCents(), order.getPayableCents(),
                        order.getCurrency(), order.getCouponCode(), newOrder.address(), order.getExpiresAt()));

        return OrderMapper.toDetail(order, OrderMapper.toItemDtos(items), List.of(OrderMapper.toDto(history)));
    }

    private static OrderItem toEntity(UUID orderId, NewOrder.NewOrderLine line) {
        OrderItem item = new OrderItem();
        item.setId(UUID.randomUUID());
        item.setOrderId(orderId);
        item.setSkuId(line.skuId());
        item.setProductId(line.productId());
        item.setProductTitle(line.productTitle());
        item.setSkuCode(line.skuCode());
        item.setSpecsJson(OrderMapper.specsJson(line.specs()));
        item.setImageUrl(line.imageUrl());
        item.setUnitPriceCents(line.unitPriceCents());
        item.setQuantity(line.quantity());
        item.setLineDiscountCents(line.lineDiscountCents());
        item.setLinePayableCents(line.linePayableCents());
        return item;
    }

    /**
     * {@code ORD} + yyyyMMdd + six characters, see ecom-contracts/domain.md.
     */
    private String nextOrderNo(Instant now) {
        for (int attempt = 0; attempt < 10; attempt++) {
            StringBuilder suffix = new StringBuilder(6);
            for (int i = 0; i < 6; i++) {
                suffix.append(ORDER_NO_ALPHABET.charAt(random.nextInt(ORDER_NO_ALPHABET.length())));
            }
            String orderNo = "ORD" + ORDER_NO_DATE.format(now) + suffix;
            if (!orderRepository.existsByOrderNo(orderNo)) {
                return orderNo;
            }
        }
        throw new IllegalStateException("Cannot generate a unique order number");
    }
}
