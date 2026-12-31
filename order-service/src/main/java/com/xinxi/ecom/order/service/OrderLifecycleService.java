package com.xinxi.ecom.order.service;

import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.OutboxService;
import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.order.order.Order;
import com.xinxi.ecom.order.order.OrderItemRepository;
import com.xinxi.ecom.order.order.OrderMapper;
import com.xinxi.ecom.order.order.OrderRepository;
import com.xinxi.ecom.order.order.OrderStatus;
import com.xinxi.ecom.order.order.OrderStatusHistory;
import com.xinxi.ecom.order.order.OrderStatusHistoryRepository;
import com.xinxi.ecom.order.web.OrderDetailDto;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * The order state machine of ecom-contracts/domain.md. Every transition writes the status history
 * and the outbox row in the same transaction; an event that does not match the current status is
 * ignored and logged.
 */
@Service
public class OrderLifecycleService {

    private static final Logger log = LoggerFactory.getLogger(OrderLifecycleService.class);

    private static final String LATE_PAYMENT = "PAYMENT_AFTER_CANCEL";

    private final OrderRepository orderRepository;
    private final OrderItemRepository orderItemRepository;
    private final OrderStatusHistoryRepository historyRepository;
    private final OrderQueryService queries;
    private final OutboxService outboxService;

    public OrderLifecycleService(OrderRepository orderRepository, OrderItemRepository orderItemRepository,
            OrderStatusHistoryRepository historyRepository, OrderQueryService queries,
            OutboxService outboxService) {
        this.orderRepository = orderRepository;
        this.orderItemRepository = orderItemRepository;
        this.historyRepository = historyRepository;
        this.queries = queries;
        this.outboxService = outboxService;
    }

    // ---- inventory events ----

    @Transactional
    public void onInventoryReserved(UUID orderId) {
        Order order = load(orderId);
        if (order == null || !expect(order, OrderStatus.PENDING, EventTypes.INVENTORY_RESERVED)) {
            return;
        }
        transition(order, OrderStatus.AWAITING_PAYMENT, EventTypes.INVENTORY_RESERVED, Instant.now());
        outboxService.enqueue(Topics.ORDER, EventTypes.ORDER_AWAITING_PAYMENT, orderId,
                new Events.OrderAwaitingPayment(order.getId(), order.getOrderNo(), order.getUserId(),
                        order.getPayableCents(), order.getCurrency(), order.getExpiresAt()));
    }

    @Transactional
    public void onInventoryReservationFailed(UUID orderId) {
        Order order = load(orderId);
        if (order == null || !expect(order, OrderStatus.PENDING, EventTypes.INVENTORY_RESERVATION_FAILED)) {
            return;
        }
        cancel(order, "OUT_OF_STOCK", null, Instant.now());
    }

    // ---- payment events ----

    @Transactional
    public void onPaymentSucceeded(UUID orderId, UUID paymentId, long paidAmountCents, Instant paidAt) {
        Order order = load(orderId);
        if (order == null) {
            return;
        }
        Instant at = paidAt == null ? Instant.now() : paidAt;
        if (order.getStatus() == OrderStatus.CANCELLED) {
            refundLatePayment(order, paymentId, paidAmountCents, at);
            return;
        }
        if (!expect(order, OrderStatus.AWAITING_PAYMENT, EventTypes.PAYMENT_SUCCEEDED)) {
            return;
        }
        if (order.getPayableCents() != paidAmountCents) {
            log.error("payment.succeeded for order {} reports {} cents but the order is payable with {} cents, ignored",
                    orderId, paidAmountCents, order.getPayableCents());
            return;
        }
        transition(order, OrderStatus.PAID, EventTypes.PAYMENT_SUCCEEDED, at);
        order.setPaymentId(paymentId);
        order.setPaidAt(at);
        outboxService.enqueue(Topics.ORDER, EventTypes.ORDER_PAID, orderId,
                new Events.OrderPaid(order.getId(), order.getOrderNo(), order.getUserId(), paymentId, paidAmountCents,
                        order.getCurrency(), order.getCouponCode(), eventItems(order), OrderMapper.address(order),
                        at));
    }

    /**
     * A payment that succeeded after the order was cancelled, by the customer or by the expiry timer:
     * the money was taken, so the order requests the refund of that payment instead of ignoring the
     * event. payment-service refuses such a success before it happens (it verifies the order again),
     * which leaves the case where the cancel and the success crossed.
     */
    private void refundLatePayment(Order order, UUID paymentId, long paidAmountCents, Instant at) {
        log.warn("payment.succeeded for cancelled order {} (payment {}): the order is refunded", order.getId(),
                paymentId);
        transition(order, OrderStatus.REFUNDING, LATE_PAYMENT, at);
        order.setPaymentId(paymentId);
        outboxService.enqueue(Topics.ORDER, EventTypes.ORDER_REFUND_REQUESTED, order.getId(),
                new Events.OrderRefundRequested(order.getId(), order.getOrderNo(), order.getUserId(), paymentId,
                        paidAmountCents, order.getCurrency(), LATE_PAYMENT, at));
    }

    @Transactional
    public void onPaymentRefunded(UUID orderId, UUID refundId, UUID paymentId, long amountCents, Instant refundedAt) {
        Order order = load(orderId);
        if (order == null || !expect(order, OrderStatus.REFUNDING, EventTypes.PAYMENT_REFUNDED)) {
            return;
        }
        Instant at = refundedAt == null ? Instant.now() : refundedAt;
        transition(order, OrderStatus.REFUNDED, EventTypes.PAYMENT_REFUNDED, at);
        order.setRefundedAt(at);
        outboxService.enqueue(Topics.ORDER, EventTypes.ORDER_REFUNDED, orderId,
                new Events.OrderRefunded(order.getId(), order.getOrderNo(), order.getUserId(), refundId, paymentId,
                        amountCents, order.getCurrency(), eventItems(order), at));
    }

    // ---- shipment events ----

    @Transactional
    public void onShipmentDispatched(UUID orderId) {
        Order order = load(orderId);
        if (order == null || !expect(order, OrderStatus.PAID, EventTypes.SHIPMENT_DISPATCHED)) {
            return;
        }
        Instant at = Instant.now();
        transition(order, OrderStatus.SHIPPED, EventTypes.SHIPMENT_DISPATCHED, at);
        order.setShippedAt(at);
    }

    @Transactional
    public void onShipmentDelivered(UUID orderId) {
        Order order = load(orderId);
        if (order == null || !expect(order, OrderStatus.SHIPPED, EventTypes.SHIPMENT_DELIVERED)) {
            return;
        }
        Instant at = Instant.now();
        transition(order, OrderStatus.COMPLETED, EventTypes.SHIPMENT_DELIVERED, at);
        order.setCompletedAt(at);
        outboxService.enqueue(Topics.ORDER, EventTypes.ORDER_COMPLETED, orderId,
                new Events.OrderCompleted(order.getId(), order.getOrderNo(), order.getUserId(), at));
    }

    // ---- customer and admin actions ----

    @Transactional
    public OrderDetailDto cancelByUser(UUID userId, UUID orderId, String reason) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> OrderQueryService.notFound(orderId));
        if (!order.getUserId().equals(userId)) {
            throw OrderQueryService.notFound(orderId);
        }
        if (order.getStatus() != OrderStatus.PENDING && order.getStatus() != OrderStatus.AWAITING_PAYMENT) {
            throw ApiException.conflict("ORDER_NOT_CANCELLABLE",
                    "Order " + orderId + " is " + order.getStatus() + " and can no longer be cancelled");
        }
        cancel(order, "USER_CANCELLED", reason, Instant.now());
        return queries.toDetail(order);
    }

    @Transactional
    public OrderDetailDto refundByAdmin(UUID orderId, String reason) {
        Order order = orderRepository.findByIdForUpdate(orderId)
                .orElseThrow(() -> OrderQueryService.notFound(orderId));
        boolean refundable = order.getStatus() == OrderStatus.PAID || order.getStatus() == OrderStatus.SHIPPED
                || order.getStatus() == OrderStatus.COMPLETED;
        if (!refundable || order.getPaymentId() == null) {
            throw ApiException.conflict("ORDER_NOT_REFUNDABLE",
                    "Order " + orderId + " is " + order.getStatus() + " and cannot be refunded");
        }
        Instant at = Instant.now();
        transition(order, OrderStatus.REFUNDING, "ADMIN_REFUND: " + reason, at);
        outboxService.enqueue(Topics.ORDER, EventTypes.ORDER_REFUND_REQUESTED, orderId,
                new Events.OrderRefundRequested(order.getId(), order.getOrderNo(), order.getUserId(),
                        order.getPaymentId(), order.getPayableCents(), order.getCurrency(), reason, at));
        return queries.toDetail(order);
    }

    /**
     * Cancels an unpaid order whose expiresAt has passed; called by the expiry timer.
     */
    @Transactional
    public void expire(UUID orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null) {
            return;
        }
        if (order.getStatus() != OrderStatus.PENDING && order.getStatus() != OrderStatus.AWAITING_PAYMENT) {
            return;
        }
        Instant now = Instant.now();
        if (order.getExpiresAt().isAfter(now)) {
            return;
        }
        cancel(order, "EXPIRED", null, now);
    }

    // ---- helpers ----

    private Order load(UUID orderId) {
        Order order = orderRepository.findByIdForUpdate(orderId).orElse(null);
        if (order == null) {
            log.warn("Event for unknown order {} ignored", orderId);
        }
        return order;
    }

    private static boolean expect(Order order, OrderStatus expected, String eventType) {
        if (order.getStatus() != expected) {
            log.info("{} ignored, order {} is {} and not {}", eventType, order.getId(), order.getStatus(), expected);
            return false;
        }
        return true;
    }

    private void transition(Order order, OrderStatus to, String reason, Instant at) {
        OrderStatusHistory history = new OrderStatusHistory(UUID.randomUUID(), order.getId(), order.getStatus(), to,
                reason, at);
        order.setStatus(to);
        order.setUpdatedAt(at);
        historyRepository.save(history);
    }

    private void cancel(Order order, String code, String text, Instant at) {
        String reason = (text == null || text.isBlank()) ? code : code + ": " + text.trim();
        transition(order, OrderStatus.CANCELLED, reason, at);
        order.setCancelReason(code);
        order.setCancelledAt(at);
        outboxService.enqueue(Topics.ORDER, EventTypes.ORDER_CANCELLED, order.getId(),
                new Events.OrderCancelled(order.getId(), order.getOrderNo(), order.getUserId(), code,
                        order.getCouponCode(), eventItems(order), at));
    }

    private List<Events.OrderItem> eventItems(Order order) {
        return OrderMapper.toEventItems(orderItemRepository.findByOrderId(order.getId()));
    }
}
