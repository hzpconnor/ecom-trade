package com.xinxi.ecom.cart.event;

import com.xinxi.ecom.cart.cart.CartService;
import com.xinxi.ecom.cart.config.CartProcessedEventStore;
import com.xinxi.ecom.commons.event.EventEnvelope;
import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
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
 * together, so the side effect is applied first and the marker is written afterwards. A cleanup that
 * fails therefore leaves no marker behind and the redelivery of the event is processed again:
 * removing hash fields twice is harmless, a marker without a cleanup loses the cart cleanup for good.
 */
@Component
public class OrderEventListener {

    public static final String GROUP = "cart-service.order";

    private static final Logger log = LoggerFactory.getLogger(OrderEventListener.class);

    private final CartProcessedEventStore processedEvents;
    private final CartService cartService;

    public OrderEventListener(CartProcessedEventStore processedEvents, CartService cartService) {
        this.processedEvents = processedEvents;
        this.cartService = cartService;
    }

    @KafkaListener(topics = Topics.ORDER, groupId = GROUP)
    public void onEvent(EventEnvelope<JsonNode> event) {
        if (processedEvents.isProcessed(GROUP, event.eventId())) {
            log.debug("Duplicate event {} ignored", event.eventId());
            return;
        }
        if (!EventTypes.ORDER_CREATED.equals(event.eventType())) {
            processedEvents.tryMarkProcessed(GROUP, event.eventId());
            log.debug("Event type {} is not handled by cart-service", event.eventType());
            return;
        }
        Events.OrderCreated payload = event.payloadAs(Events.OrderCreated.class);
        List<Events.OrderItem> items = payload.items() == null ? List.of() : payload.items();
        List<UUID> skuIds = items.stream().map(Events.OrderItem::skuId).filter(Objects::nonNull).toList();
        cartService.removeOrderedItems(payload.userId(), skuIds);
        processedEvents.tryMarkProcessed(GROUP, event.eventId());
        log.info("Removed {} ordered SKUs from the cart of user {} for order {}", skuIds.size(),
                payload.userId(), payload.orderId());
    }
}
