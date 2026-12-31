package com.xinxi.ecom.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;

import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.model.Address;
import com.xinxi.ecom.commons.outbox.OutboxService;
import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.order.order.Order;
import com.xinxi.ecom.order.order.OrderItemRepository;
import com.xinxi.ecom.order.order.OrderMapper;
import com.xinxi.ecom.order.order.OrderRepository;
import com.xinxi.ecom.order.order.OrderStatus;
import com.xinxi.ecom.order.order.OrderStatusHistory;
import com.xinxi.ecom.order.order.OrderStatusHistoryRepository;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class OrderLifecycleServiceTest {

    private static final UUID ORDER_ID = UUID.randomUUID();
    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID PAYMENT_ID = UUID.randomUUID();
    private static final long PAYABLE_CENTS = 900L;

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private OrderItemRepository orderItemRepository;

    @Mock
    private OrderStatusHistoryRepository historyRepository;

    @Mock
    private OrderQueryService queries;

    @Mock
    private OutboxService outboxService;

    private OrderLifecycleService lifecycle;

    @BeforeEach
    void setUp() {
        lifecycle = new OrderLifecycleService(orderRepository, orderItemRepository, historyRepository, queries,
                outboxService);
    }

    // ---- inventory events ----

    @Test
    void inventoryReservedMovesPendingToAwaitingPayment() {
        Order order = order(OrderStatus.PENDING);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.onInventoryReserved(ORDER_ID);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        assertThat(historyReason()).isEqualTo(EventTypes.INVENTORY_RESERVED);
        Events.OrderAwaitingPayment payload = payload(Events.OrderAwaitingPayment.class);
        assertThat(payload.orderId()).isEqualTo(ORDER_ID);
        assertThat(payload.payableCents()).isEqualTo(PAYABLE_CENTS);
        assertThat(payload.currency()).isEqualTo("CNY");
    }

    @Test
    void inventoryReservedIsIgnoredWhenTheOrderIsNotPending() {
        Order order = order(OrderStatus.AWAITING_PAYMENT);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.onInventoryReserved(ORDER_ID);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        then(outboxService).shouldHaveNoInteractions();
        then(historyRepository).shouldHaveNoInteractions();
    }

    @Test
    void anEventForAnUnknownOrderIsIgnored() {
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.empty());

        lifecycle.onInventoryReserved(ORDER_ID);

        then(outboxService).shouldHaveNoInteractions();
        then(historyRepository).shouldHaveNoInteractions();
    }

    @Test
    void reservationFailedCancelsTheOrderWithOutOfStock() {
        Order order = order(OrderStatus.PENDING);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.onInventoryReservationFailed(ORDER_ID);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(order.getCancelReason()).isEqualTo("OUT_OF_STOCK");
        assertThat(order.getCancelledAt()).isNotNull();
        assertThat(payload(Events.OrderCancelled.class).reason()).isEqualTo("OUT_OF_STOCK");
    }

    // ---- payment events ----

    @Test
    void paymentSucceededMovesAwaitingPaymentToPaid() {
        Order order = order(OrderStatus.AWAITING_PAYMENT);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));
        Instant paidAt = Instant.parse("2026-12-29T12:30:00Z");

        lifecycle.onPaymentSucceeded(ORDER_ID, PAYMENT_ID, PAYABLE_CENTS, paidAt);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        assertThat(order.getPaymentId()).isEqualTo(PAYMENT_ID);
        assertThat(order.getPaidAt()).isEqualTo(paidAt);
        Events.OrderPaid payload = payload(Events.OrderPaid.class);
        assertThat(payload.paymentId()).isEqualTo(PAYMENT_ID);
        assertThat(payload.paidAmountCents()).isEqualTo(PAYABLE_CENTS);
        assertThat(payload.paidAt()).isEqualTo(paidAt);
        assertThat(payload.shippingAddress().recipientName()).isEqualTo("Recipient");
    }

    @Test
    void paymentSucceededWithAnotherAmountIsIgnored() {
        Order order = order(OrderStatus.AWAITING_PAYMENT);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.onPaymentSucceeded(ORDER_ID, PAYMENT_ID, PAYABLE_CENTS - 100, Instant.now());

        assertThat(order.getStatus()).isEqualTo(OrderStatus.AWAITING_PAYMENT);
        assertThat(order.getPaymentId()).isNull();
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void paymentSucceededIsIgnoredWhileTheOrderIsPending() {
        Order order = order(OrderStatus.PENDING);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.onPaymentSucceeded(ORDER_ID, PAYMENT_ID, PAYABLE_CENTS, Instant.now());

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING);
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void paymentSucceededForACancelledOrderRequestsTheRefund() {
        Order order = order(OrderStatus.CANCELLED);
        order.setCancelReason("USER_CANCELLED");
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.onPaymentSucceeded(ORDER_ID, PAYMENT_ID, PAYABLE_CENTS, Instant.parse("2026-12-29T12:30:00Z"));

        assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDING);
        assertThat(order.getPaymentId()).isEqualTo(PAYMENT_ID);
        assertThat(order.getPaidAt()).isNull();
        assertThat(historyReason()).isEqualTo("PAYMENT_AFTER_CANCEL");
        Events.OrderRefundRequested payload = payload(Events.OrderRefundRequested.class);
        assertThat(payload.paymentId()).isEqualTo(PAYMENT_ID);
        assertThat(payload.amountCents()).isEqualTo(PAYABLE_CENTS);
        assertThat(payload.reason()).isEqualTo("PAYMENT_AFTER_CANCEL");
    }

    @Test
    void paymentRefundedMovesRefundingToRefunded() {
        Order order = order(OrderStatus.REFUNDING);
        order.setPaymentId(PAYMENT_ID);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));
        Instant refundedAt = Instant.parse("2026-12-29T13:00:00Z");

        lifecycle.onPaymentRefunded(ORDER_ID, UUID.randomUUID(), PAYMENT_ID, PAYABLE_CENTS, refundedAt);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(order.getRefundedAt()).isEqualTo(refundedAt);
        assertThat(payload(Events.OrderRefunded.class).amountCents()).isEqualTo(PAYABLE_CENTS);
    }

    // ---- shipment events ----

    @Test
    void shipmentDispatchedMovesPaidToShipped() {
        Order order = order(OrderStatus.PAID);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.onShipmentDispatched(ORDER_ID);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.SHIPPED);
        assertThat(order.getShippedAt()).isNotNull();
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void shipmentDeliveredMovesShippedToCompleted() {
        Order order = order(OrderStatus.SHIPPED);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.onShipmentDelivered(ORDER_ID);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.COMPLETED);
        assertThat(order.getCompletedAt()).isNotNull();
        assertThat(payload(Events.OrderCompleted.class).orderId()).isEqualTo(ORDER_ID);
    }

    // ---- customer and admin actions ----

    @Test
    void cancelByUserCancelsAnUnpaidOrder() {
        Order order = order(OrderStatus.AWAITING_PAYMENT);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.cancelByUser(USER_ID, ORDER_ID, "changed my mind");

        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(order.getCancelReason()).isEqualTo("USER_CANCELLED");
        assertThat(historyReason()).isEqualTo("USER_CANCELLED: changed my mind");
        assertThat(payload(Events.OrderCancelled.class).reason()).isEqualTo("USER_CANCELLED");
    }

    @Test
    void cancelByUserReportsAForeignOrderAsNotFound() {
        Order order = order(OrderStatus.PENDING);
        order.setUserId(UUID.randomUUID());
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        assertThatThrownBy(() -> lifecycle.cancelByUser(USER_ID, ORDER_ID, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("ORDER_NOT_FOUND");
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING);
    }

    @Test
    void cancelByUserRejectsAPaidOrder() {
        Order order = order(OrderStatus.PAID);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        assertThatThrownBy(() -> lifecycle.cancelByUser(USER_ID, ORDER_ID, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("ORDER_NOT_CANCELLABLE");
        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void refundByAdminMovesAPaidOrderToRefunding() {
        Order order = order(OrderStatus.PAID);
        order.setPaymentId(PAYMENT_ID);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.refundByAdmin(ORDER_ID, "damaged box");

        assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDING);
        assertThat(historyReason()).isEqualTo("ADMIN_REFUND: damaged box");
        Events.OrderRefundRequested payload = payload(Events.OrderRefundRequested.class);
        assertThat(payload.paymentId()).isEqualTo(PAYMENT_ID);
        assertThat(payload.amountCents()).isEqualTo(PAYABLE_CENTS);
        assertThat(payload.reason()).isEqualTo("damaged box");
    }

    @Test
    void refundByAdminRejectsAnUnpaidOrder() {
        Order order = order(OrderStatus.AWAITING_PAYMENT);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        assertThatThrownBy(() -> lifecycle.refundByAdmin(ORDER_ID, "damaged box"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("ORDER_NOT_REFUNDABLE");
        then(outboxService).shouldHaveNoInteractions();
    }

    // ---- expiry ----

    @Test
    void expireCancelsAnOverdueUnpaidOrder() {
        Order order = order(OrderStatus.PENDING);
        order.setExpiresAt(Instant.now().minusSeconds(60));
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.expire(ORDER_ID);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(order.getCancelReason()).isEqualTo("EXPIRED");
        assertThat(payload(Events.OrderCancelled.class).reason()).isEqualTo("EXPIRED");
    }

    @Test
    void expireKeepsAnOrderThatIsNotDueYet() {
        Order order = order(OrderStatus.PENDING);
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.expire(ORDER_ID);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PENDING);
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void expireKeepsAPaidOrder() {
        Order order = order(OrderStatus.PAID);
        order.setExpiresAt(Instant.now().minusSeconds(60));
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.of(order));

        lifecycle.expire(ORDER_ID);

        assertThat(order.getStatus()).isEqualTo(OrderStatus.PAID);
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void expireIgnoresAnUnknownOrder() {
        given(orderRepository.findByIdForUpdate(ORDER_ID)).willReturn(Optional.empty());

        lifecycle.expire(ORDER_ID);

        then(outboxService).shouldHaveNoInteractions();
        then(historyRepository).shouldHaveNoInteractions();
    }

    // ---- fixtures ----

    private static Order order(OrderStatus status) {
        Order order = new Order();
        order.setId(ORDER_ID);
        order.setOrderNo("ORD20261229ABCDEF");
        order.setUserId(USER_ID);
        order.setStatus(status);
        order.setItemsTotalCents(1000);
        order.setDiscountTotalCents(100);
        order.setPayableCents(PAYABLE_CENTS);
        order.setCurrency("CNY");
        order.setShippingAddressJson(OrderMapper.addressJson(new Address("Recipient", "13800000000", "Province",
                "City", "District", "Detail", "000000")));
        order.setExpiresAt(Instant.now().plusSeconds(1800));
        order.setCreatedAt(Instant.now());
        order.setUpdatedAt(Instant.now());
        return order;
    }

    private String historyReason() {
        ArgumentCaptor<OrderStatusHistory> captor = ArgumentCaptor.forClass(OrderStatusHistory.class);
        then(historyRepository).should().save(captor.capture());
        return captor.getValue().getReason();
    }

    private <T> T payload(Class<T> type) {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        then(outboxService).should().enqueue(eq(Topics.ORDER), any(), eq(ORDER_ID), captor.capture());
        return type.cast(captor.getValue());
    }
}
