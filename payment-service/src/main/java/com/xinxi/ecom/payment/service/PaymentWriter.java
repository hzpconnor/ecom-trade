package com.xinxi.ecom.payment.service;

import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.OutboxService;
import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.payment.client.InternalOrderDto;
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
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Transactional part of payment-service: every state change and its outbox row share one
 * transaction.
 */
@Service
public class PaymentWriter {

    private static final Logger log = LoggerFactory.getLogger(PaymentWriter.class);
    private static final String DEFAULT_REFUND_REASON = "ADMIN_REFUND";
    private static final String DEFAULT_FAILURE_REASON = "SIMULATED_FAILURE";

    private final PaymentRepository paymentRepository;
    private final RefundRepository refundRepository;
    private final OutboxService outboxService;

    public PaymentWriter(PaymentRepository paymentRepository, RefundRepository refundRepository,
            OutboxService outboxService) {
        this.paymentRepository = paymentRepository;
        this.refundRepository = refundRepository;
        this.outboxService = outboxService;
    }

    /**
     * Returns the pending payment of the order, or creates the next attempt. A pending payment whose
     * expiresAt has passed is expired first, so that the customer can retry right away.
     */
    @Transactional
    public PaymentDto createOrGetPending(InternalOrderDto order, UUID userId, Duration ttl) {
        Instant now = Instant.now();
        Optional<Payment> pending = paymentRepository.findByOrderIdAndStatus(order.orderId(), PaymentStatus.PENDING);
        if (pending.isPresent()) {
            Payment payment = pending.get();
            if (!payment.getExpiresAt().isBefore(now)) {
                requireSameAmount(payment, order);
                return PaymentDto.from(payment);
            }
            expire(payment, now);
            // The partial unique index uq_payments_pending must see the old row as EXPIRED before the
            // insert of the next attempt; Hibernate would otherwise insert before it updates.
            paymentRepository.flush();
        }
        int attemptNo = paymentRepository.findMaxAttemptNo(order.orderId()) + 1;
        // A payment never outlives the payment window of its order.
        Instant expiresAt = order.expiresAt().isBefore(now.plus(ttl)) ? order.expiresAt() : now.plus(ttl);
        Payment payment = new Payment(UUID.randomUUID(), order.orderId(), userId, order.payableCents(),
                order.currency(), PaymentMethod.SIMULATED, PaymentStatus.PENDING, attemptNo, expiresAt, null, now,
                now);
        paymentRepository.save(payment);
        outboxService.enqueue(Topics.PAYMENT, EventTypes.PAYMENT_CREATED, payment.getId(),
                new Events.PaymentCreated(payment.getId(), payment.getOrderId(), userId, payment.getAmountCents(),
                        payment.getCurrency(), attemptNo, payment.getExpiresAt()));
        return PaymentDto.from(payment);
    }

    /**
     * The pending payment that a concurrent request created, or null.
     */
    @Transactional(readOnly = true)
    public PaymentDto pendingOrNull(InternalOrderDto order) {
        return paymentRepository.findByOrderIdAndStatus(order.orderId(), PaymentStatus.PENDING)
                .map(payment -> {
                    requireSameAmount(payment, order);
                    return PaymentDto.from(payment);
                })
                .orElse(null);
    }

    /**
     * Expires a pending payment whose expiresAt has passed.
     *
     * @return the expired payment, or null when the payment is not pending or not due
     */
    @Transactional
    public PaymentDto expireIfDue(UUID paymentId, UUID callerId, boolean admin) {
        Payment payment = load(paymentId, callerId, admin);
        Instant now = Instant.now();
        if (payment.getStatus() == PaymentStatus.PENDING && payment.getExpiresAt().isBefore(now)) {
            expire(payment, now);
            return PaymentDto.from(payment);
        }
        return null;
    }

    /**
     * Applies the outcome of the simulated cashier to a pending payment.
     */
    @Transactional
    public PaymentDto applyOutcome(UUID paymentId, UUID callerId, boolean admin, SimulationOutcome outcome,
            String reason) {
        Payment payment = load(paymentId, callerId, admin);
        if (payment.getStatus() != PaymentStatus.PENDING) {
            throw ApiException.conflict("PAYMENT_NOT_PENDING",
                    "Payment " + paymentId + " is " + payment.getStatus() + " and can no longer be simulated");
        }
        Instant now = Instant.now();
        payment.setUpdatedAt(now);
        switch (outcome) {
            case SUCCESS -> {
                payment.setStatus(PaymentStatus.SUCCEEDED);
                payment.setCompletedAt(now);
                outboxService.enqueue(Topics.PAYMENT, EventTypes.PAYMENT_SUCCEEDED, payment.getId(),
                        new Events.PaymentSucceeded(payment.getId(), payment.getOrderId(), payment.getUserId(),
                                payment.getAmountCents(), payment.getCurrency(), now));
            }
            case FAILURE -> {
                String failureReason = (reason == null || reason.isBlank()) ? DEFAULT_FAILURE_REASON : reason;
                fail(payment, failureReason, now);
            }
            case EXPIRE -> expire(payment, now);
            default -> throw new IllegalStateException("Unsupported outcome " + outcome);
        }
        return PaymentDto.from(payment);
    }

    /**
     * Ends a pending attempt whose order can no longer be paid, so that it can never succeed later.
     */
    @Transactional
    public PaymentDto failNotPayable(UUID paymentId, UUID callerId, boolean admin, String reason) {
        Payment payment = load(paymentId, callerId, admin);
        if (payment.getStatus() != PaymentStatus.PENDING) {
            throw ApiException.conflict("PAYMENT_NOT_PENDING",
                    "Payment " + paymentId + " is " + payment.getStatus() + " and can no longer be simulated");
        }
        fail(payment, reason, Instant.now());
        return PaymentDto.from(payment);
    }

    /**
     * Refunds the succeeded payment of an order; the simulated cashier settles the refund at once.
     * A second refund for the same payment is ignored.
     */
    @Transactional
    public void refund(Events.OrderRefundRequested request) {
        if (request.paymentId() == null) {
            log.error("order.refund-requested for order {} has no payment id and is ignored", request.orderId());
            return;
        }
        if (refundRepository.existsByPaymentId(request.paymentId())) {
            log.info("Payment {} was already refunded, order.refund-requested is ignored", request.paymentId());
            return;
        }
        Payment payment = paymentRepository.findById(request.paymentId()).orElse(null);
        if (payment == null || payment.getStatus() != PaymentStatus.SUCCEEDED
                || !payment.getOrderId().equals(request.orderId())) {
            log.error("order.refund-requested for order {} cannot be refunded: payment {} is missing, not succeeded "
                    + "or belongs to another order", request.orderId(), request.paymentId());
            return;
        }
        if (request.amountCents() != payment.getAmountCents()) {
            log.warn("order.refund-requested for order {} asks for {} cents but payment {} is for {} cents; "
                    + "the payment amount is refunded", request.orderId(), request.amountCents(), payment.getId(),
                    payment.getAmountCents());
        }
        Instant now = Instant.now();
        String reason = (request.reason() == null || request.reason().isBlank()) ? DEFAULT_REFUND_REASON
                : request.reason();
        Refund refund = new Refund(UUID.randomUUID(), payment.getId(), payment.getOrderId(), payment.getUserId(),
                payment.getAmountCents(), reason, RefundStatus.SUCCEEDED, now, now);
        refundRepository.save(refund);
        outboxService.enqueue(Topics.PAYMENT, EventTypes.PAYMENT_REFUNDED, payment.getId(),
                new Events.PaymentRefunded(refund.getId(), payment.getId(), payment.getOrderId(), payment.getUserId(),
                        refund.getAmountCents(), payment.getCurrency(), reason, now));
        log.info("Refunded payment {} of order {}", payment.getId(), payment.getOrderId());
    }

    private void expire(Payment payment, Instant now) {
        payment.setStatus(PaymentStatus.EXPIRED);
        payment.setCompletedAt(now);
        payment.setUpdatedAt(now);
        outboxService.enqueue(Topics.PAYMENT, EventTypes.PAYMENT_EXPIRED, payment.getId(),
                new Events.PaymentExpired(payment.getId(), payment.getOrderId(), payment.getUserId(), now));
    }

    private void fail(Payment payment, String reason, Instant now) {
        payment.setStatus(PaymentStatus.FAILED);
        payment.setCompletedAt(now);
        payment.setUpdatedAt(now);
        outboxService.enqueue(Topics.PAYMENT, EventTypes.PAYMENT_FAILED, payment.getId(),
                new Events.PaymentFailed(payment.getId(), payment.getOrderId(), payment.getUserId(), reason));
    }

    private static void requireSameAmount(Payment payment, InternalOrderDto order) {
        if (payment.getAmountCents() != order.payableCents()) {
            throw ApiException.conflict("PAYMENT_AMOUNT_MISMATCH", "The pending payment of order " + order.orderId()
                    + " is for " + payment.getAmountCents() + " cents but the order is payable with "
                    + order.payableCents() + " cents");
        }
    }

    private Payment load(UUID paymentId, UUID callerId, boolean admin) {
        Payment payment = paymentRepository.findByIdForUpdate(paymentId).orElseThrow(() -> notFound(paymentId));
        if (!admin && (callerId == null || !payment.getUserId().equals(callerId))) {
            throw notFound(paymentId);
        }
        return payment;
    }

    private static ApiException notFound(UUID paymentId) {
        return ApiException.notFound("PAYMENT_NOT_FOUND", "Payment " + paymentId + " does not exist");
    }
}
