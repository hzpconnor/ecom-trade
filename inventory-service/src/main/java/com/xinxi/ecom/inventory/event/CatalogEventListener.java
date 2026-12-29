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
 * Creates an empty stock row for every new SKU.
 */
@Component
public class CatalogEventListener {

    public static final String GROUP = "inventory-service.catalog";

    private static final Logger log = LoggerFactory.getLogger(CatalogEventListener.class);

    private final ProcessedEventStore processedEventStore;
    private final InventoryService inventoryService;

    public CatalogEventListener(ProcessedEventStore processedEventStore, InventoryService inventoryService) {
        this.processedEventStore = processedEventStore;
        this.inventoryService = inventoryService;
    }

    @KafkaListener(topics = Topics.CATALOG, groupId = GROUP)
    @Transactional
    public void onEvent(EventEnvelope<JsonNode> event) {
        if (!processedEventStore.tryMarkProcessed(GROUP, event.eventId())) {
            log.debug("Duplicate event {} ignored", event.eventId());
            return;
        }
        if (!EventTypes.SKU_CREATED.equals(event.eventType())) {
            log.debug("Event type {} is not handled by inventory-service", event.eventType());
            return;
        }
        Events.SkuChanged payload = event.payloadAs(Events.SkuChanged.class);
        inventoryService.createStockRow(payload.skuId());
    }
}
