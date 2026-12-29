package com.xinxi.ecom.payment.service;

import com.xinxi.ecom.payment.payment.PaymentRepository;
import com.xinxi.ecom.payment.payment.PaymentStatus;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Expires pending payments after their expiresAt. Every payment is expired in its own transaction.
 */
@Component
public class PaymentExpiryScheduler {

    private static final Logger log = LoggerFactory.getLogger(PaymentExpiryScheduler.class);
    private static final int BATCH_SIZE = 100;

    private final PaymentRepository paymentRepository;
    private final PaymentWriter writer;

    public PaymentExpiryScheduler(PaymentRepository paymentRepository, PaymentWriter writer) {
        this.paymentRepository = paymentRepository;
        this.writer = writer;
    }

    @Scheduled(fixedDelayString = "${ecom.payment.expiry-interval-ms:30000}")
    public void expireOverduePayments() {
        List<UUID> overdue = paymentRepository.findExpiredIds(PaymentStatus.PENDING, Instant.now(),
                PageRequest.of(0, BATCH_SIZE));
        for (UUID paymentId : overdue) {
            try {
                writer.expireIfDue(paymentId, null, true);
            } catch (RuntimeException e) {
                log.error("Payment {} could not be expired", paymentId, e);
            }
        }
    }
}
