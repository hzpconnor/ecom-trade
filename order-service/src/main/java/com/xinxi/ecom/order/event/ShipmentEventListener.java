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
 * Consumes ecom.shipment.events. The idempotency marker and the status change share one transaction.
 */
@Component
public class ShipmentEventListener {

    public static final String GROUP = "order-service.shipment";

    private static final Logger log = LoggerFactory.getLogger(ShipmentEventListener.class);

    private final ProcessedEventStore processedEventStore;
    private final OrderLifecycleService lifecycle;

    public ShipmentEventListener(ProcessedEventStore processedEventStore, OrderLifecycleService lifecycle) {
        this.processedEventStore = processedEventStore;
        this.lifecycle = lifecycle;
    }

    @KafkaListener(topics = Topics.SHIPMENT, groupId = GROUP)
    @Transactional
    public void onEvent(EventEnvelope<JsonNode> event) {
        if (!processedEventStore.tryMarkProcessed(GROUP, event.eventId())) {
            log.debug("Duplicate event {} ignored", event.eventId());
            return;
        }
        switch (event.eventType()) {
            case EventTypes.SHIPMENT_DISPATCHED -> {
                Events.ShipmentDispatched payload = event.payloadAs(Events.ShipmentDispatched.class);
                lifecycle.onShipmentDispatched(payload.orderId());
            }
            case EventTypes.SHIPMENT_DELIVERED -> {
                Events.ShipmentDelivered payload = event.payloadAs(Events.ShipmentDelivered.class);
                lifecycle.onShipmentDelivered(payload.orderId());
            }
            default -> log.debug("Event type {} is not handled by order-service", event.eventType());
        }
    }
}
