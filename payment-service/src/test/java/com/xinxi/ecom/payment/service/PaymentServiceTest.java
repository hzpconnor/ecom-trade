package com.xinxi.ecom.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.payment.client.InternalOrderDto;
import com.xinxi.ecom.payment.client.InternalOrderItem;
import com.xinxi.ecom.payment.client.OrderGateway;
import com.xinxi.ecom.payment.payment.Payment;
import com.xinxi.ecom.payment.payment.PaymentDto;
import com.xinxi.ecom.payment.payment.PaymentMethod;
import com.xinxi.ecom.payment.payment.PaymentRepository;
import com.xinxi.ecom.payment.payment.PaymentStatus;
import com.xinxi.ecom.payment.payment.Refund;
import com.xinxi.ecom.payment.payment.RefundDto;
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
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;

@ExtendWith(MockitoExtension.class)
class PaymentServiceTest {

    private static final UUID ORDER_ID = UUID.randomUUID();
    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID OTHER_USER_ID = UUID.randomUUID();
    private static final UUID PAYMENT_ID = UUID.randomUUID();
    private static final long AMOUNT = 999800L;

    @Mock
    private OrderGateway gateway;

    @Mock
    private PaymentWriter writer;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private RefundRepository refundRepository;

    private PaymentService paymentService;

    @BeforeEach
    void setUp() {
        paymentService = new PaymentService(gateway, writer, paymentRepository, refundRepository,
                Duration.ofMinutes(15));
    }

    // ---- create ----

    @Test
    void createVerifiesTheOrderAndDelegatesToTheWriter() {
        InternalOrderDto order = order(USER_ID, "AWAITING_PAYMENT");
        given(gateway.order(ORDER_ID)).willReturn(order);
        PaymentDto created = dto(PaymentStatus.PENDING);
        given(writer.createOrGetPending(order, USER_ID, Duration.ofMinutes(15))).willReturn(created);

        assertThat(paymentService.create(USER_ID, ORDER_ID)).isEqualTo(created);
    }

    @Test
    void createRejectsAnOrderOfAnotherUser() {
        given(gateway.order(ORDER_ID)).willReturn(order(OTHER_USER_ID, "AWAITING_PAYMENT"));

        assertThatThrownBy(() -> paymentService.create(USER_ID, ORDER_ID))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("FORBIDDEN");
        then(writer).shouldHaveNoInteractions();
    }

    @Test
    void createRejectsAnOrderThatIsNotPayable() {
        given(gateway.order(ORDER_ID)).willReturn(order(USER_ID, "PENDING"));

        assertThatThrownBy(() -> paymentService.create(USER_ID, ORDER_ID))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("ORDER_NOT_PAYABLE");
        then(writer).shouldHaveNoInteractions();
    }

    @Test
    void createRejectsAnOrderThatAlreadyExpired() {
        given(gateway.order(ORDER_ID))
                .willReturn(order(USER_ID, "AWAITING_PAYMENT", Instant.now().minusSeconds(1)));

        assertThatThrownBy(() -> paymentService.create(USER_ID, ORDER_ID))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("ORDER_NOT_PAYABLE");
        then(writer).shouldHaveNoInteractions();
    }

    @Test
    void createFailsWhenTheOrderHasNoExpiry() {
        given(gateway.order(ORDER_ID)).willReturn(order(USER_ID, "AWAITING_PAYMENT", null));

        assertThatThrownBy(() -> paymentService.create(USER_ID, ORDER_ID))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("DOWNSTREAM_UNAVAILABLE");
        then(writer).shouldHaveNoInteractions();
    }

    @Test
    void createReplaysThePendingPaymentOfAConcurrentRequest() {
        InternalOrderDto order = order(USER_ID, "AWAITING_PAYMENT");
        given(gateway.order(ORDER_ID)).willReturn(order);
        PaymentDto pending = dto(PaymentStatus.PENDING);
        given(writer.createOrGetPending(order, USER_ID, Duration.ofMinutes(15)))
                .willThrow(new DataIntegrityViolationException("uq_payments_pending"));
        given(writer.pendingOrNull(order)).willReturn(pending);

        assertThat(paymentService.create(USER_ID, ORDER_ID)).isEqualTo(pending);
    }

    @Test
    void createFailsWhenTheConcurrentPaymentCannotBeFound() {
        InternalOrderDto order = order(USER_ID, "AWAITING_PAYMENT");
        given(gateway.order(ORDER_ID)).willReturn(order);
        given(writer.createOrGetPending(order, USER_ID, Duration.ofMinutes(15)))
                .willThrow(new DataIntegrityViolationException("uq_payments_pending"));
        given(writer.pendingOrNull(order)).willReturn(null);

        assertThatThrownBy(() -> paymentService.create(USER_ID, ORDER_ID))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // ---- reads ----

    @Test
    void getHidesAForeignPayment() {
        given(paymentRepository.findById(PAYMENT_ID))
                .willReturn(Optional.of(payment(USER_ID, PaymentStatus.SUCCEEDED)));

        assertThat(paymentService.get(PAYMENT_ID, USER_ID, false).paymentId()).isEqualTo(PAYMENT_ID);
        assertThat(paymentService.get(PAYMENT_ID, OTHER_USER_ID, true).paymentId()).isEqualTo(PAYMENT_ID);
        assertThatThrownBy(() -> paymentService.get(PAYMENT_ID, OTHER_USER_ID, false))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_NOT_FOUND");
    }

    @Test
    void getFailsForAnUnknownPayment() {
        given(paymentRepository.findById(PAYMENT_ID)).willReturn(Optional.empty());

        assertThatThrownBy(() -> paymentService.get(PAYMENT_ID, USER_ID, false))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_NOT_FOUND");
    }

    @Test
    void listByOrderKeepsTheNewestAttemptFirstAndHidesForeignAttempts() {
        Payment first = payment(USER_ID, PaymentStatus.FAILED);
        Payment second = payment(USER_ID, PaymentStatus.SUCCEEDED);
        Payment foreign = payment(OTHER_USER_ID, PaymentStatus.PENDING);
        given(paymentRepository.findByOrderIdOrderByAttemptNoDesc(ORDER_ID))
                .willReturn(List.of(foreign, second, first));

        assertThat(paymentService.listByOrder(ORDER_ID, USER_ID, false))
                .extracting(PaymentDto::status)
                .containsExactly(PaymentStatus.SUCCEEDED, PaymentStatus.FAILED);
        assertThat(paymentService.listByOrder(ORDER_ID, USER_ID, true)).hasSize(3);
        assertThat(paymentService.listByOrder(ORDER_ID, OTHER_USER_ID, false))
                .extracting(PaymentDto::status)
                .containsExactly(PaymentStatus.PENDING);
    }

    // ---- simulate ----

    @Test
    void simulateAppliesTheOutcomeOfAPendingPayment() {
        PaymentDto succeeded = dto(PaymentStatus.SUCCEEDED);
        given(writer.expireIfDue(PAYMENT_ID, USER_ID, false)).willReturn(null);
        given(paymentRepository.findById(PAYMENT_ID)).willReturn(Optional.of(payment(USER_ID, PaymentStatus.PENDING)));
        given(gateway.order(ORDER_ID)).willReturn(order(USER_ID, "AWAITING_PAYMENT"));
        given(writer.applyOutcome(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null)).willReturn(succeeded);

        assertThat(paymentService.simulate(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null))
                .isEqualTo(succeeded);
    }

    @Test
    void simulateFailsForAPaymentThatExpiredInTheMeantime() {
        PaymentDto expired = dto(PaymentStatus.EXPIRED);
        given(writer.expireIfDue(PAYMENT_ID, USER_ID, false)).willReturn(expired);

        assertThatThrownBy(() -> paymentService.simulate(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_EXPIRED");
        then(writer).should(never()).applyOutcome(any(), any(), eq(false), any(), any());
        then(gateway).shouldHaveNoInteractions();
    }

    @Test
    void simulateRefusesSuccessWhenTheOrderIsNoLongerPayable() {
        given(writer.expireIfDue(PAYMENT_ID, USER_ID, false)).willReturn(null);
        given(paymentRepository.findById(PAYMENT_ID)).willReturn(Optional.of(payment(USER_ID, PaymentStatus.PENDING)));
        given(gateway.order(ORDER_ID)).willReturn(order(USER_ID, "CANCELLED"));

        assertThatThrownBy(() -> paymentService.simulate(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("ORDER_NOT_PAYABLE");
        then(writer).should().failNotPayable(PAYMENT_ID, USER_ID, false, "ORDER_NOT_PAYABLE");
        then(writer).should(never()).applyOutcome(any(), any(), eq(false), any(), any());
    }

    @Test
    void simulateRefusesSuccessWhenTheOrderExpired() {
        given(writer.expireIfDue(PAYMENT_ID, USER_ID, false)).willReturn(null);
        given(paymentRepository.findById(PAYMENT_ID)).willReturn(Optional.of(payment(USER_ID, PaymentStatus.PENDING)));
        given(gateway.order(ORDER_ID))
                .willReturn(order(USER_ID, "AWAITING_PAYMENT", Instant.now().minusSeconds(1)));

        assertThatThrownBy(() -> paymentService.simulate(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("ORDER_NOT_PAYABLE");
        then(writer).should().failNotPayable(PAYMENT_ID, USER_ID, false, "ORDER_NOT_PAYABLE");
        then(writer).should(never()).applyOutcome(any(), any(), eq(false), any(), any());
    }

    @Test
    void simulateKeepsThePaymentPendingWhenTheOrderCannotBeVerified() {
        given(writer.expireIfDue(PAYMENT_ID, USER_ID, false)).willReturn(null);
        given(paymentRepository.findById(PAYMENT_ID)).willReturn(Optional.of(payment(USER_ID, PaymentStatus.PENDING)));
        given(gateway.order(ORDER_ID)).willThrow(ApiException.serviceUnavailable("order-service is unavailable"));

        assertThatThrownBy(() -> paymentService.simulate(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("DOWNSTREAM_UNAVAILABLE");
        then(writer).should(never()).failNotPayable(any(), any(), eq(false), any());
        then(writer).should(never()).applyOutcome(any(), any(), eq(false), any(), any());
    }

    @Test
    void simulateDoesNotVerifyTheOrderForTheOtherOutcomes() {
        PaymentDto failed = dto(PaymentStatus.FAILED);
        given(writer.expireIfDue(PAYMENT_ID, USER_ID, false)).willReturn(null);
        given(writer.applyOutcome(PAYMENT_ID, USER_ID, false, SimulationOutcome.FAILURE, "card declined"))
                .willReturn(failed);

        assertThat(paymentService.simulate(PAYMENT_ID, USER_ID, false, SimulationOutcome.FAILURE, "card declined"))
                .isEqualTo(failed);
        then(gateway).shouldHaveNoInteractions();
    }

    @Test
    void simulateDoesNotVerifyTheOrderOfAPaymentThatIsNotPending() {
        given(writer.expireIfDue(PAYMENT_ID, USER_ID, false)).willReturn(null);
        given(paymentRepository.findById(PAYMENT_ID)).willReturn(Optional.of(payment(USER_ID, PaymentStatus.FAILED)));
        given(writer.applyOutcome(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null))
                .willThrow(ApiException.conflict("PAYMENT_NOT_PENDING", "not pending"));

        assertThatThrownBy(() -> paymentService.simulate(PAYMENT_ID, USER_ID, false, SimulationOutcome.SUCCESS, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PAYMENT_NOT_PENDING");
        then(gateway).shouldHaveNoInteractions();
    }

    // ---- admin lists ----

    @Test
    @SuppressWarnings("unchecked")
    void listAdminReturnsThePageEnvelope() {
        given(paymentRepository.findAll(any(Specification.class), any(Pageable.class)))
                .willReturn(new PageImpl<>(List.of(payment(USER_ID, PaymentStatus.SUCCEEDED)),
                        PageRequest.of(0, 20), 1));

        var page = paymentService.listAdmin(PaymentStatus.SUCCEEDED, ORDER_ID, USER_ID, 0, 20);

        assertThat(page.items()).hasSize(1);
        assertThat(page.page()).isZero();
        assertThat(page.size()).isEqualTo(20);
        assertThat(page.totalElements()).isEqualTo(1);
        assertThat(page.totalPages()).isEqualTo(1);
    }

    @Test
    void listRefundsFiltersByOrder() {
        Refund refund = new Refund(UUID.randomUUID(), PAYMENT_ID, ORDER_ID, USER_ID, AMOUNT, "damaged box",
                RefundStatus.SUCCEEDED, Instant.now(), Instant.now());
        given(refundRepository.findByOrderId(eq(ORDER_ID), any(Pageable.class)))
                .willReturn(new PageImpl<>(List.of(refund)));
        given(refundRepository.findAll(any(Pageable.class))).willReturn(new PageImpl<>(List.of()));

        assertThat(paymentService.listRefunds(ORDER_ID, 0, 20).items())
                .extracting(RefundDto::reason)
                .containsExactly("damaged box");
        assertThat(paymentService.listRefunds(null, 0, 20).items()).isEmpty();
    }

    // ---- fixtures ----

    private static InternalOrderDto order(UUID userId, String status) {
        return order(userId, status, Instant.now().plusSeconds(1800));
    }

    private static InternalOrderDto order(UUID userId, String status, Instant expiresAt) {
        return new InternalOrderDto(ORDER_ID, "ORD20261229ABCDEF", userId, status, AMOUNT, "CNY", expiresAt, null,
                List.of(new InternalOrderItem(UUID.randomUUID(), 2)));
    }

    private static Payment payment(UUID userId, PaymentStatus status) {
        Instant now = Instant.now();
        return new Payment(PAYMENT_ID, ORDER_ID, userId, AMOUNT, "CNY", PaymentMethod.SIMULATED, status, 1,
                now.plusSeconds(900), status == PaymentStatus.PENDING ? null : now, now, now);
    }

    private static PaymentDto dto(PaymentStatus status) {
        Instant now = Instant.now();
        return new PaymentDto(PAYMENT_ID, ORDER_ID, USER_ID, AMOUNT, "CNY", PaymentMethod.SIMULATED, status, 1,
                "/pay/" + PAYMENT_ID, now.plusSeconds(900), status == PaymentStatus.PENDING ? null : now, now);
    }
}
