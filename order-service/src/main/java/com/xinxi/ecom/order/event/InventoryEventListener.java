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
 * Consumes ecom.inventory.events. The idempotency marker and the status change share one
 * transaction.
 */
@Component
public class InventoryEventListener {

    public static final String GROUP = "order-service.inventory";

    private static final Logger log = LoggerFactory.getLogger(InventoryEventListener.class);

    private final ProcessedEventStore processedEventStore;
    private final OrderLifecycleService lifecycle;

    public InventoryEventListener(ProcessedEventStore processedEventStore, OrderLifecycleService lifecycle) {
        this.processedEventStore = processedEventStore;
        this.lifecycle = lifecycle;
    }

    @KafkaListener(topics = Topics.INVENTORY, groupId = GROUP)
    @Transactional
    public void onEvent(EventEnvelope<JsonNode> event) {
        if (!processedEventStore.tryMarkProcessed(GROUP, event.eventId())) {
            log.debug("Duplicate event {} ignored", event.eventId());
            return;
        }
        switch (event.eventType()) {
            case EventTypes.INVENTORY_RESERVED -> {
                Events.InventoryReserved payload = event.payloadAs(Events.InventoryReserved.class);
                lifecycle.onInventoryReserved(payload.orderId());
            }
            case EventTypes.INVENTORY_RESERVATION_FAILED -> {
                Events.InventoryReservationFailed payload =
                        event.payloadAs(Events.InventoryReservationFailed.class);
                lifecycle.onInventoryReservationFailed(payload.orderId());
            }
            default -> log.debug("Event type {} is not handled by order-service", event.eventType());
        }
    }
}
