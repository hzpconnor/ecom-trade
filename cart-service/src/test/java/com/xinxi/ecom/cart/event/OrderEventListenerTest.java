package com.xinxi.ecom.cart.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;

import com.xinxi.ecom.cart.cart.CartService;
import com.xinxi.ecom.cart.config.CartProcessedEventStore;
import com.xinxi.ecom.commons.event.EventEnvelope;
import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.json.EventJson;
import com.xinxi.ecom.commons.model.Address;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.JsonNode;

@ExtendWith(MockitoExtension.class)
class OrderEventListenerTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID SKU_ID = UUID.randomUUID();
    private static final UUID ORDER_ID = UUID.randomUUID();

    @Mock
    private CartService cartService;

    private InMemoryMarkers markers;

    private OrderEventListener listener;

    @BeforeEach
    void setUp() {
        markers = new InMemoryMarkers();
        listener = new OrderEventListener(markers, cartService);
    }

    @Test
    void orderCreatedRemovesTheOrderedSkusAndThenMarksTheEvent() {
        UUID eventId = UUID.randomUUID();

        listener.onEvent(event(eventId, EventTypes.ORDER_CREATED, orderCreated()));

        then(cartService).should().removeOrderedItems(USER_ID, List.of(SKU_ID));
        assertThat(markers.marked).containsExactly(eventId);
    }

    @Test
    void aFailedCleanupLeavesNoMarkerAndTheRetryAppliesIt() {
        UUID eventId = UUID.randomUUID();
        EventEnvelope<JsonNode> event = event(eventId, EventTypes.ORDER_CREATED, orderCreated());
        doThrow(new RedisConnectionFailureException("redis is down")).doNothing()
                .when(cartService).removeOrderedItems(eq(USER_ID), any());

        assertThatThrownBy(() -> listener.onEvent(event))
                .isInstanceOf(RedisConnectionFailureException.class);
        assertThat(markers.marked).isEmpty();

        // the redelivery is not a duplicate: the cleanup is applied and only then marked
        listener.onEvent(event);

        then(cartService).should(times(2)).removeOrderedItems(USER_ID, List.of(SKU_ID));
        assertThat(markers.marked).containsExactly(eventId);
    }

    @Test
    void aRedeliveryOfAProcessedEventIsIgnored() {
        UUID eventId = UUID.randomUUID();
        EventEnvelope<JsonNode> event = event(eventId, EventTypes.ORDER_CREATED, orderCreated());

        listener.onEvent(event);
        listener.onEvent(event);

        then(cartService).should(times(1)).removeOrderedItems(USER_ID, List.of(SKU_ID));
    }

    @Test
    void anEventThatIsNotOrderCreatedIsMarkedAndIgnored() {
        UUID eventId = UUID.randomUUID();

        listener.onEvent(event(eventId, EventTypes.ORDER_PAID, Map.of("orderId", ORDER_ID.toString())));

        then(cartService).shouldHaveNoInteractions();
        assertThat(markers.marked).containsExactly(eventId);
    }

    // ---- fixtures ----

    private static EventEnvelope<JsonNode> event(UUID eventId, String eventType, Object payload) {
        JsonNode node = EventJson.mapper().readTree(EventJson.toJson(payload));
        return new EventEnvelope<>(eventId, eventType, Instant.now(), ORDER_ID, 1, null, node);
    }

    private static Events.OrderCreated orderCreated() {
        Events.OrderItem item = new Events.OrderItem(SKU_ID, UUID.randomUUID(), "Product", "SKU-CODE", Map.of(),
                null, 1000, 2, 0, 2000);
        Address address = new Address("Recipient", "13800000000", "Province", "City", "District", "Detail", "000000");
        return new Events.OrderCreated(ORDER_ID, "ORD20261229ABCDEF", USER_ID, List.of(item), 2000, 0, 2000, "CNY",
                null, address, Instant.now().plusSeconds(1800));
    }

    /**
     * In-memory stand-in for the Redis markers: a marker exists exactly when it was written.
     */
    private static final class InMemoryMarkers extends CartProcessedEventStore {

        private final Set<UUID> marked = new HashSet<>();

        private InMemoryMarkers() {
            super(mock(StringRedisTemplate.class), Duration.ofDays(7));
        }

        @Override
        public boolean isProcessed(String consumerGroup, UUID eventId) {
            return marked.contains(eventId);
        }

        @Override
        public boolean tryMarkProcessed(String consumerGroup, UUID eventId) {
            return marked.add(eventId);
        }
    }
}
