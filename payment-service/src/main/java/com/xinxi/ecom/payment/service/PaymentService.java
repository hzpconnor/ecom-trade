package com.xinxi.ecom.payment.service;

import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.PageResponse;
import com.xinxi.ecom.payment.client.InternalOrderDto;
import com.xinxi.ecom.payment.client.OrderGateway;
import com.xinxi.ecom.payment.payment.Payment;
import com.xinxi.ecom.payment.payment.PaymentDto;
import com.xinxi.ecom.payment.payment.PaymentRepository;
import com.xinxi.ecom.payment.payment.PaymentStatus;
import com.xinxi.ecom.payment.payment.Refund;
import com.xinxi.ecom.payment.payment.RefundDto;
import com.xinxi.ecom.payment.payment.RefundRepository;
import com.xinxi.ecom.payment.payment.SimulationOutcome;
import jakarta.persistence.criteria.Predicate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Payment use cases. Creating a payment verifies the order through order-service first; the order
 * call runs outside a database transaction.
 */
@Service
public class PaymentService {

    public static final String PAYABLE_STATUS = "AWAITING_PAYMENT";

    private final OrderGateway gateway;
    private final PaymentWriter writer;
    private final PaymentRepository paymentRepository;
    private final RefundRepository refundRepository;
    private final Duration ttl;

    public PaymentService(OrderGateway gateway, PaymentWriter writer, PaymentRepository paymentRepository,
            RefundRepository refundRepository, @Value("${ecom.payment.ttl:15m}") Duration ttl) {
        this.gateway = gateway;
        this.writer = writer;
        this.paymentRepository = paymentRepository;
        this.refundRepository = refundRepository;
        this.ttl = ttl;
    }

    public PaymentDto create(UUID userId, UUID orderId) {
        InternalOrderDto order = gateway.order(orderId);
        if (!userId.equals(order.userId())) {
            throw ApiException.forbidden("Order " + orderId + " belongs to another user");
        }
        if (!PAYABLE_STATUS.equals(order.status())) {
            throw ApiException.conflict("ORDER_NOT_PAYABLE",
                    "Order " + orderId + " is " + order.status() + " and cannot be paid");
        }
        try {
            return writer.createOrGetPending(order, userId, ttl);
        } catch (DataIntegrityViolationException e) {
            // A concurrent request created the pending payment of this order first.
            PaymentDto pending = writer.pendingOrNull(order);
            if (pending == null) {
                throw e;
            }
            return pending;
        }
    }

    /**
     * A customer only sees own payments; a foreign payment is reported as not found.
     */
    @Transactional(readOnly = true)
    public PaymentDto get(UUID paymentId, UUID callerId, boolean admin) {
        Payment payment = paymentRepository.findById(paymentId).orElseThrow(() -> notFound(paymentId));
        if (!admin && !payment.getUserId().equals(callerId)) {
            throw notFound(paymentId);
        }
        return PaymentDto.from(payment);
    }

    /**
     * All attempts of the order, newest first. A customer only sees own attempts.
     */
    @Transactional(readOnly = true)
    public List<PaymentDto> listByOrder(UUID orderId, UUID callerId, boolean admin) {
        return paymentRepository.findByOrderIdOrderByAttemptNoDesc(orderId).stream()
                .filter(payment -> admin || payment.getUserId().equals(callerId))
                .map(PaymentDto::from)
                .toList();
    }

    public PaymentDto simulate(UUID paymentId, UUID callerId, boolean admin, SimulationOutcome outcome,
            String reason) {
        PaymentDto expired = writer.expireIfDue(paymentId, callerId, admin);
        if (expired != null) {
            throw ApiException.conflict("PAYMENT_EXPIRED",
                    "Payment " + paymentId + " expired at " + expired.completedAt());
        }
        return writer.applyOutcome(paymentId, callerId, admin, outcome, reason);
    }

    @Transactional(readOnly = true)
    public PageResponse<PaymentDto> listAdmin(PaymentStatus status, UUID orderId, UUID userId, int page, int size) {
        Specification<Payment> specification = (root, query, criteriaBuilder) -> {
            List<Predicate> predicates = new ArrayList<>();
            if (status != null) {
                predicates.add(criteriaBuilder.equal(root.get("status"), status));
            }
            if (orderId != null) {
                predicates.add(criteriaBuilder.equal(root.get("orderId"), orderId));
            }
            if (userId != null) {
                predicates.add(criteriaBuilder.equal(root.get("userId"), userId));
            }
            return criteriaBuilder.and(predicates.toArray(new Predicate[0]));
        };
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Payment> result = paymentRepository.findAll(specification, pageable);
        return PageResponse.of(result.getContent().stream().map(PaymentDto::from).toList(), page, result.getSize(),
                result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public PageResponse<RefundDto> listRefunds(UUID orderId, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Refund> result = orderId == null
                ? refundRepository.findAll(pageable)
                : refundRepository.findByOrderId(orderId, pageable);
        return PageResponse.of(result.getContent().stream().map(RefundDto::from).toList(), page, result.getSize(),
                result.getTotalElements());
    }

    private static ApiException notFound(UUID paymentId) {
        return ApiException.notFound("PAYMENT_NOT_FOUND", "Payment " + paymentId + " does not exist");
    }
}
