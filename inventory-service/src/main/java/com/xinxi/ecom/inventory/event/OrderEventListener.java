package com.xinxi.ecom.inventory.event;

import com.xinxi.ecom.commons.event.EventEnvelope;
import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.ProcessedEventStore;
import com.xinxi.ecom.inventory.service.InventoryService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;

/**
 * Drives the reservations from the order events. The idempotency marker and the side effect share
 * one transaction; an event whose outcome is already reflected in the state is ignored.
 */
@Component
public class OrderEventListener {

    public static final String GROUP = "inventory-service.order";

    private static final Logger log = LoggerFactory.getLogger(OrderEventListener.class);

    private final ProcessedEventStore processedEventStore;
    private final InventoryService inventoryService;

    public OrderEventListener(ProcessedEventStore processedEventStore, InventoryService inventoryService) {
        this.processedEventStore = processedEventStore;
        this.inventoryService = inventoryService;
    }

    @KafkaListener(topics = Topics.ORDER, groupId = GROUP)
    @Transactional
    public void onEvent(EventEnvelope<JsonNode> event) {
        if (!processedEventStore.tryMarkProcessed(GROUP, event.eventId())) {
            log.debug("Duplicate event {} ignored", event.eventId());
            return;
        }
        switch (event.eventType()) {
            case EventTypes.ORDER_CREATED -> {
                Events.OrderCreated payload = event.payloadAs(Events.OrderCreated.class);
                inventoryService.reserve(payload.orderId(), payload.userId(), payload.items());
            }
            case EventTypes.ORDER_PAID -> {
                Events.OrderPaid payload = event.payloadAs(Events.OrderPaid.class);
                inventoryService.commit(payload.orderId(), payload.userId());
            }
            case EventTypes.ORDER_CANCELLED -> {
                Events.OrderCancelled payload = event.payloadAs(Events.OrderCancelled.class);
                inventoryService.release(payload.orderId(), payload.userId());
            }
            case EventTypes.ORDER_REFUNDED -> {
                Events.OrderRefunded payload = event.payloadAs(Events.OrderRefunded.class);
                inventoryService.restock(payload.orderId(), payload.userId());
            }
            default -> log.debug("Event type {} is not handled by inventory-service", event.eventType());
        }
    }
}
