package com.xinxi.ecom.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.OutboxService;
import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.payment.client.InternalOrderDto;
import com.xinxi.ecom.payment.client.InternalOrderItem;
import com.xinxi.ecom.payment.payment.Payment;
import com.xinxi.ecom.payment.payment.PaymentDto;
import com.xinxi.ecom.payment.payment.PaymentMethod;
import com.xinxi.ecom.payment.payment.PaymentRepository;
import com.xinxi.ecom.payment.payment.PaymentStatus;
import com.xinxi.ecom.payment.payment.Refund;
import com.xinxi.ecom.payment.payment.RefundRepository;
import com.xinxi.ecom.payment.payment.RefundStatus;
import com.xinxi.ecom.payment.payment.SimulationOutcome;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class PaymentWriterTest {

    private static final UUID ORDER_ID = UUID.randomUUID();
    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID OTHER_USER_ID = UUID.randomUUID();
    private static final UUID PAYMENT_ID = UUID.randomUUID();
    private static final long AMOUNT = 999800L;
    private static final Duration TTL = Duration.ofMinutes(15);

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private RefundRepository refundRepository;

    @Mock
    private OutboxService outboxService;

    private PaymentWriter writer;

    @BeforeEach
    void setUp() {
        writer = new PaymentWriter(paymentRepository, refundRepository, outboxService);
    }

    // ---- create ----

    @Test
    void createOrGetPendingCreatesTheFirstAttempt() {
        given(paymentRepository.findByOrderIdAndStatus(ORDER_ID, PaymentStatus.PENDING)).willReturn(Optional.empty());
        given(paymentRepository.findMaxAttemptNo(ORDER_ID)).willReturn(0);

        PaymentDto created = writer.createOrGetPending(order(AMOUNT), USER_ID, TTL);

        assertThat(created.orderId()).isEqualTo(ORDER_ID);
        assertThat(created.userId()).isEqualTo(USER_ID);
        assertThat(created.amountCents()).isEqualTo(AMOUNT);
        assertThat(created.currency()).isEqualTo("CNY");
        assertThat(created.method()).isEqualTo(PaymentMethod.SIMULATED);
        assertThat(created.status()).isEqualTo(PaymentStatus.PENDING);
        assertThat(created.attemptNo()).isEqualTo(1);
        assertThat(created.cashierPath()).isEqualTo("/pay/" + created.paymentId());
        assertThat(created.expiresAt()).isAfter(Instant.now().plusSeconds(890));
        assertThat(created.completedAt()).isNull();
        ArgumentCaptor<Payment> saved = ArgumentCaptor.forClass(Payment.class);
        then(paymentRepository).should().save(saved.capture());
        Events.PaymentCreated payload = payload(Events.PaymentCreated.class, saved.getValue().getId());
        assertThat(payload.orderId()).isEqualTo(ORDER_ID);
        assertThat(payload.attemptNo()).isEqualTo(1);
        assertThat(payload.amountCents()).isEqualTo(AMOUNT);
    }

    @Test
    void createOrGetPendingClampsTheExpiryToTheOrder() {
        Instant orderExpiry = Instant.now().plusSeconds(120);
        given(paymentRepository.findByOrderIdAndStatus(ORDER_ID, PaymentStatus.PENDING)).willReturn(Optional.empty());
        given(paymentRepository.findMaxAttemptNo(ORDER_ID)).willReturn(0);

        PaymentDto created = writer.createOrGetPending(order(AMOUNT, orderExpiry), USER_ID, TTL);

        assertThat(created.expiresAt()).isEqualTo(orderExpiry);
        ArgumentCaptor<Payment> saved = ArgumentCaptor.forClass(Payment.class);
        then(paymentRepository).should().save(saved.capture());
        assertThat(saved.getValue().getExpiresAt()).isEqualTo(orderExpiry);
        assertThat(payload(Events.PaymentCreated.class, saved.getValue().getId()).expiresAt())
                .isEqualTo(orderExpiry);
    }

    @Test
    void createOrGetPendingReturnsTheExistingPendingPayment() {
        Payment pending = payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600));
        given(paymentRepository.findByOrderIdAndStatus(ORDER_ID, PaymentStatus.PENDING))
                .willReturn(Optional.of(pending));

        PaymentDto created = writer.createOrGetPending(order(AMOUNT), USER_ID, TTL);

        assertThat(created.paymentId()).isEqualTo(PAYMENT_ID);
        assertThat(created.attemptNo()).isEqualTo(1);
        then(paymentRepository).should(never()).save(any());
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void createOrGetPendingRejectsAPendingPaymentWithAnotherAmount() {
        Payment pending = payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600));
        given(paymentRepository.findByOrderIdAndStatus(ORDER_ID, PaymentStatus.PENDING))
                .willReturn(Optional.of(pending));

        assertThatThrownBy(() -> writer.createOrGetPending(order(AMOUNT - 100), USER_ID, TTL))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_AMOUNT_MISMATCH");
        then(paymentRepository).should(never()).save(any());
    }

    @Test
    void createOrGetPendingExpiresAnOverduePendingPaymentAndStartsTheNextAttempt() {
        Payment overdue = payment(PaymentStatus.PENDING, Instant.now().minusSeconds(60));
        given(paymentRepository.findByOrderIdAndStatus(ORDER_ID, PaymentStatus.PENDING))
                .willReturn(Optional.of(overdue));
        given(paymentRepository.findMaxAttemptNo(ORDER_ID)).willReturn(1);

        PaymentDto created = writer.createOrGetPending(order(AMOUNT), USER_ID, TTL);

        assertThat(overdue.getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        assertThat(overdue.getCompletedAt()).isNotNull();
        assertThat(created.attemptNo()).isEqualTo(2);
        assertThat(created.status()).isEqualTo(PaymentStatus.PENDING);
        // the expiry must reach the database before the next attempt is inserted
        then(paymentRepository).should().flush();
        then(outboxService).should().enqueue(eq(Topics.PAYMENT), eq(EventTypes.PAYMENT_EXPIRED), eq(PAYMENT_ID),
                any());
    }

    @Test
    void pendingOrNullReturnsThePendingPaymentAndChecksTheAmount() {
        Payment pending = payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600));
        given(paymentRepository.findByOrderIdAndStatus(ORDER_ID, PaymentStatus.PENDING))
                .willReturn(Optional.of(pending));

        assertThat(writer.pendingOrNull(order(AMOUNT))).isNotNull();
        assertThatThrownBy(() -> writer.pendingOrNull(order(AMOUNT - 1)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_AMOUNT_MISMATCH");
    }

    @Test
    void pendingOrNullIsEmptyWithoutAPendingPayment() {
        given(paymentRepository.findByOrderIdAndStatus(ORDER_ID, PaymentStatus.PENDING)).willReturn(Optional.empty());

        assertThat(writer.pendingOrNull(order(AMOUNT))).isNull();
    }

    // ---- simulate ----

    @Test
    void applyOutcomeSuccessMarksThePaymentSucceeded() {
        Payment payment = payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600));
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(payment));

        PaymentDto simulated = writer.applyOutcome(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null);

        assertThat(simulated.status()).isEqualTo(PaymentStatus.SUCCEEDED);
        assertThat(simulated.completedAt()).isNotNull();
        Events.PaymentSucceeded payload = payload(Events.PaymentSucceeded.class, PAYMENT_ID);
        assertThat(payload.orderId()).isEqualTo(ORDER_ID);
        assertThat(payload.amountCents()).isEqualTo(AMOUNT);
        assertThat(payload.currency()).isEqualTo("CNY");
    }

    @Test
    void applyOutcomeFailureMarksThePaymentFailed() {
        Payment payment = payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600));
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(payment));

        PaymentDto simulated = writer.applyOutcome(PAYMENT_ID, USER_ID, false, SimulationOutcome.FAILURE,
                "card declined");

        assertThat(simulated.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(payload(Events.PaymentFailed.class, PAYMENT_ID).reason()).isEqualTo("card declined");
    }

    @Test
    void applyOutcomeExpireMarksThePaymentExpired() {
        Payment payment = payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600));
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(payment));

        PaymentDto simulated = writer.applyOutcome(PAYMENT_ID, USER_ID, false, SimulationOutcome.EXPIRE, null);

        assertThat(simulated.status()).isEqualTo(PaymentStatus.EXPIRED);
        assertThat(payload(Events.PaymentExpired.class, PAYMENT_ID).orderId()).isEqualTo(ORDER_ID);
    }

    @Test
    void applyOutcomeRejectsAPaymentThatIsNotPending() {
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID))
                .willReturn(Optional.of(payment(PaymentStatus.SUCCEEDED, Instant.now().plusSeconds(600))));

        assertThatThrownBy(() -> writer.applyOutcome(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_NOT_PENDING");
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void applyOutcomeHidesAForeignPayment() {
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID))
                .willReturn(Optional.of(payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600))));

        assertThatThrownBy(() -> writer.applyOutcome(PAYMENT_ID, OTHER_USER_ID, false, SimulationOutcome.SUCCESS, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_NOT_FOUND");
    }

    @Test
    void applyOutcomeFailsForAnUnknownPayment() {
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> writer.applyOutcome(PAYMENT_ID, USER_ID, true, SimulationOutcome.SUCCESS, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_NOT_FOUND");
    }

    // ---- order that is no longer payable ----

    @Test
    void failNotPayableMarksThePaymentFailed() {
        Payment payment = payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600));
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(payment));

        PaymentDto failed = writer.failNotPayable(PAYMENT_ID, USER_ID, false, "ORDER_NOT_PAYABLE");

        assertThat(failed.status()).isEqualTo(PaymentStatus.FAILED);
        assertThat(failed.completedAt()).isNotNull();
        assertThat(payload(Events.PaymentFailed.class, PAYMENT_ID).reason()).isEqualTo("ORDER_NOT_PAYABLE");
        then(paymentRepository).should(never()).save(any());
    }

    @Test
    void failNotPayableRejectsAPaymentThatIsNotPending() {
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID))
                .willReturn(Optional.of(payment(PaymentStatus.SUCCEEDED, Instant.now().plusSeconds(600))));

        assertThatThrownBy(() -> writer.failNotPayable(PAYMENT_ID, USER_ID, false, "ORDER_NOT_PAYABLE"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_NOT_PENDING");
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void failNotPayableHidesAForeignPayment() {
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID))
                .willReturn(Optional.of(payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600))));

        assertThatThrownBy(() -> writer.failNotPayable(PAYMENT_ID, OTHER_USER_ID, false, "ORDER_NOT_PAYABLE"))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_NOT_FOUND");
    }

    // ---- expiry ----

    @Test
    void expireIfDueExpiresAnOverduePendingPayment() {
        Payment payment = payment(PaymentStatus.PENDING, Instant.now().minusSeconds(1));
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID)).willReturn(Optional.of(payment));

        PaymentDto expired = writer.expireIfDue(PAYMENT_ID, null, true);

        assertThat(expired).isNotNull();
        assertThat(expired.status()).isEqualTo(PaymentStatus.EXPIRED);
        assertThat(payload(Events.PaymentExpired.class, PAYMENT_ID).orderId()).isEqualTo(ORDER_ID);
    }

    @Test
    void expireIfDueKeepsAPaymentThatIsNotDueOrNotPending() {
        given(paymentRepository.findByIdForUpdate(PAYMENT_ID))
                .willReturn(Optional.of(payment(PaymentStatus.PENDING, Instant.now().plusSeconds(600))),
                        Optional.of(payment(PaymentStatus.SUCCEEDED, Instant.now().minusSeconds(600))));

        assertThat(writer.expireIfDue(PAYMENT_ID, null, true)).isNull();
        assertThat(writer.expireIfDue(PAYMENT_ID, null, true)).isNull();
        then(outboxService).shouldHaveNoInteractions();
    }

    // ---- refund ----

    @Test
    void refundCreatesTheRefundAndEmitsPaymentRefunded() {
        given(refundRepository.existsByPaymentId(PAYMENT_ID)).willReturn(false);
        given(paymentRepository.findById(PAYMENT_ID))
                .willReturn(Optional.of(payment(PaymentStatus.SUCCEEDED, Instant.now().plusSeconds(600))));

        writer.refund(refundRequested(AMOUNT, "damaged box"));

        ArgumentCaptor<Refund> saved = ArgumentCaptor.forClass(Refund.class);
        then(refundRepository).should().save(saved.capture());
        Refund refund = saved.getValue();
        assertThat(refund.getPaymentId()).isEqualTo(PAYMENT_ID);
        assertThat(refund.getOrderId()).isEqualTo(ORDER_ID);
        assertThat(refund.getUserId()).isEqualTo(USER_ID);
        assertThat(refund.getAmountCents()).isEqualTo(AMOUNT);
        assertThat(refund.getReason()).isEqualTo("damaged box");
        assertThat(refund.getStatus()).isEqualTo(RefundStatus.SUCCEEDED);
        assertThat(refund.getCompletedAt()).isNotNull();
        Events.PaymentRefunded payload = payload(Events.PaymentRefunded.class, PAYMENT_ID);
        assertThat(payload.refundId()).isEqualTo(refund.getId());
        assertThat(payload.amountCents()).isEqualTo(AMOUNT);
        assertThat(payload.reason()).isEqualTo("damaged box");
    }

    @Test
    void refundRefundsThePaymentAmountWhenTheEventAmountDiffers() {
        given(refundRepository.existsByPaymentId(PAYMENT_ID)).willReturn(false);
        given(paymentRepository.findById(PAYMENT_ID))
                .willReturn(Optional.of(payment(PaymentStatus.SUCCEEDED, Instant.now().plusSeconds(600))));

        writer.refund(refundRequested(AMOUNT - 500, null));

        then(refundRepository).should().save(any(Refund.class));
        assertThat(payload(Events.PaymentRefunded.class, PAYMENT_ID).amountCents()).isEqualTo(AMOUNT);
        assertThat(payload(Events.PaymentRefunded.class, PAYMENT_ID).reason()).isEqualTo("ADMIN_REFUND");
    }

    @Test
    void refundIsIgnoredForAPaymentThatWasAlreadyRefunded() {
        given(refundRepository.existsByPaymentId(PAYMENT_ID)).willReturn(true);

        writer.refund(refundRequested(AMOUNT, "damaged box"));

        then(paymentRepository).shouldHaveNoInteractions();
        then(refundRepository).should(never()).save(any());
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void refundIsIgnoredWhenThePaymentIsMissingOrNotSucceeded() {
        given(refundRepository.existsByPaymentId(PAYMENT_ID)).willReturn(false);
        given(paymentRepository.findById(PAYMENT_ID))
                .willReturn(Optional.empty(),
                        Optional.of(payment(PaymentStatus.FAILED, Instant.now().plusSeconds(600))));

        writer.refund(refundRequested(AMOUNT, "damaged box"));
        writer.refund(refundRequested(AMOUNT, "damaged box"));

        then(refundRepository).should(never()).save(any());
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void refundIsIgnoredWithoutAPaymentId() {
        writer.refund(new Events.OrderRefundRequested(ORDER_ID, "ORD20261229ABCDEF", USER_ID, null, AMOUNT, "CNY",
                "damaged box", Instant.now()));

        then(refundRepository).shouldHaveNoInteractions();
        then(paymentRepository).shouldHaveNoInteractions();
    }

    // ---- fixtures ----

    private static InternalOrderDto order(long payableCents) {
        return order(payableCents, Instant.now().plusSeconds(1800));
    }

    private static InternalOrderDto order(long payableCents, Instant expiresAt) {
        return new InternalOrderDto(ORDER_ID, "ORD20261229ABCDEF", USER_ID, "AWAITING_PAYMENT", payableCents, "CNY",
                expiresAt, null, List.of(new InternalOrderItem(UUID.randomUUID(), 2)));
    }

    private static Payment payment(PaymentStatus status, Instant expiresAt) {
        Instant now = Instant.now();
        return new Payment(PAYMENT_ID, ORDER_ID, USER_ID, AMOUNT, "CNY", PaymentMethod.SIMULATED, status, 1, expiresAt,
                status == PaymentStatus.PENDING ? null : now, now, now);
    }

    private static Events.OrderRefundRequested refundRequested(long amountCents, String reason) {
        return new Events.OrderRefundRequested(ORDER_ID, "ORD20261229ABCDEF", USER_ID, PAYMENT_ID, amountCents, "CNY",
                reason, Instant.now());
    }

    private <T> T payload(Class<T> type, UUID aggregateId) {
        ArgumentCaptor<Object> captor = ArgumentCaptor.forClass(Object.class);
        then(outboxService).should().enqueue(eq(Topics.PAYMENT), anyString(), eq(aggregateId), captor.capture());
        return type.cast(captor.getValue());
    }
}
