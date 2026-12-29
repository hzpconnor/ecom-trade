package com.xinxi.ecom.payment.event;

import com.xinxi.ecom.commons.event.EventEnvelope;
import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.ProcessedEventStore;
import com.xinxi.ecom.payment.service.PaymentWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Refunds are triggered by order.refund-requested only, never by a direct HTTP call. The idempotency
 * marker and the refund row share one transaction.
 */
@Component
public class OrderEventListener {

    public static final String GROUP = "payment-service.order";

    private static final Logger log = LoggerFactory.getLogger(OrderEventListener.class);

    private final ProcessedEventStore processedEventStore;
    private final PaymentWriter writer;

    public OrderEventListener(ProcessedEventStore processedEventStore, PaymentWriter writer) {
        this.processedEventStore = processedEventStore;
        this.writer = writer;
    }

    @KafkaListener(topics = Topics.ORDER, groupId = GROUP)
    @Transactional
    public void onEvent(EventEnvelope<JsonNode> event) {
        if (!processedEventStore.tryMarkProcessed(GROUP, event.eventId())) {
            log.debug("Duplicate event {} ignored", event.eventId());
            return;
        }
        if (!EventTypes.ORDER_REFUND_REQUESTED.equals(event.eventType())) {
            log.debug("Event type {} is not handled by payment-service", event.eventType());
            return;
        }
        writer.refund(event.payloadAs(Events.OrderRefundRequested.class));
    }
}
