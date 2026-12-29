package com.xinxi.ecom.cart.event;

import com.xinxi.ecom.cart.cart.CartService;
import com.xinxi.ecom.commons.event.EventEnvelope;
import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.ProcessedEventStore;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;

/**
 * Removes the ordered SKUs from the cart when an order is created. The idempotency marker lives in
 * Redis (see CartConfig); there is no transaction that could hold the marker and the side effect
 * together, and removing hash fields twice is harmless.
 */
@Component
public class OrderEventListener {

    public static final String GROUP = "cart-service.order";

    private static final Logger log = LoggerFactory.getLogger(OrderEventListener.class);

    private final ProcessedEventStore processedEventStore;
    private final CartService cartService;

    public OrderEventListener(ProcessedEventStore processedEventStore, CartService cartService) {
        this.processedEventStore = processedEventStore;
        this.cartService = cartService;
    }

    @KafkaListener(topics = Topics.ORDER, groupId = GROUP)
    public void onEvent(EventEnvelope<JsonNode> event) {
        if (!processedEventStore.tryMarkProcessed(GROUP, event.eventId())) {
            log.debug("Duplicate event {} ignored", event.eventId());
            return;
        }
        if (!EventTypes.ORDER_CREATED.equals(event.eventType())) {
            log.debug("Event type {} is not handled by cart-service", event.eventType());
            return;
        }
        Events.OrderCreated payload = event.payloadAs(Events.OrderCreated.class);
        List<Events.OrderItem> items = payload.items() == null ? List.of() : payload.items();
        List<UUID> skuIds = items.stream().map(Events.OrderItem::skuId).filter(Objects::nonNull).toList();
        cartService.removeOrderedItems(payload.userId(), skuIds);
        log.info("Removed {} ordered SKUs from the cart of user {} for order {}", skuIds.size(),
                payload.userId(), payload.orderId());
    }
}
