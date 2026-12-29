package com.xinxi.ecom.order.event;

import com.xinxi.ecom.commons.event.EventEnvelope;
import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.ProcessedEventStore;
import com.xinxi.ecom.order.service.OrderLifecycleService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Consumes ecom.payment.events. The idempotency marker and the status change share one transaction.
 */
@Component
public class PaymentEventListener {

    public static final String GROUP = "order-service.payment";

    private static final Logger log = LoggerFactory.getLogger(PaymentEventListener.class);

    private final ProcessedEventStore processedEventStore;
    private final OrderLifecycleService lifecycle;

    public PaymentEventListener(ProcessedEventStore processedEventStore, OrderLifecycleService lifecycle) {
        this.processedEventStore = processedEventStore;
        this.lifecycle = lifecycle;
    }

    @KafkaListener(topics = Topics.PAYMENT, groupId = GROUP)
    @Transactional
    public void onEvent(EventEnvelope<JsonNode> event) {
        if (!processedEventStore.tryMarkProcessed(GROUP, event.eventId())) {
            log.debug("Duplicate event {} ignored", event.eventId());
            return;
        }
        switch (event.eventType()) {
            case EventTypes.PAYMENT_SUCCEEDED -> {
                Events.PaymentSucceeded payload = event.payloadAs(Events.PaymentSucceeded.class);
                lifecycle.onPaymentSucceeded(payload.orderId(), payload.paymentId(), payload.amountCents(),
                        payload.paidAt());
            }
            case EventTypes.PAYMENT_REFUNDED -> {
                Events.PaymentRefunded payload = event.payloadAs(Events.PaymentRefunded.class);
                lifecycle.onPaymentRefunded(payload.orderId(), payload.refundId(), payload.paymentId(),
                        payload.amountCents(), payload.refundedAt());
            }
            default -> log.debug("Event type {} is not handled by order-service", event.eventType());
        }
    }
}
