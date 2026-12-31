package com.xinxi.ecom.cart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.xinxi.ecom.cart.cart.CartEntry;
import com.xinxi.ecom.cart.cart.CartItemDto;
import com.xinxi.ecom.cart.cart.CartService;
import com.xinxi.ecom.cart.event.OrderEventListener;
import com.xinxi.ecom.commons.event.EventEnvelope;
import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.json.EventJson;
import com.xinxi.ecom.commons.model.Address;
import com.xinxi.ecom.commons.test.AbstractInfraIT;
import com.xinxi.ecom.commons.test.JwtTestSupport;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.RedisSystemException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;

/**
 * cart-service against embedded Redis and embedded Kafka: the HTTP contract, the Redis layout of
 * ecom-contracts/topology.md and the {@code order.created} consumer with its idempotency marker.
 */
@SpringBootTest
@AutoConfigureMockMvc
class CartServiceIT extends AbstractInfraIT {

    private static final UUID USER_ID = UUID.fromString("44444444-4444-4444-8444-444444444444");
    private static final String KEY = CartService.KEY_PREFIX + USER_ID;

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @MockitoSpyBean
    private CartService cartService;

    @BeforeEach
    void clearCart() {
        redisTemplate.delete(KEY);
    }

    // ---- HTTP contract ----

    @Test
    void getCartRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/v1/cart"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void anEmptyCartHasNoItems() throws Exception {
        mockMvc.perform(get("/api/v1/cart").with(JwtTestSupport.customer(USER_ID)))
                .andExpect(status().isOk())
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.items").isEmpty())
                .andExpect(jsonPath("$.itemCount").value(0))
                .andExpect(jsonPath("$.updatedAt").doesNotExist());
    }

    @Test
    void itemsCanBeAddedUpdatedRemovedAndCleared() throws Exception {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();

        mockMvc.perform(post("/api/v1/cart/items").with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addBody(first, 2)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].skuId").value(first.toString()))
                .andExpect(jsonPath("$.items[0].quantity").value(2))
                .andExpect(jsonPath("$.itemCount").value(2))
                .andExpect(jsonPath("$.updatedAt").isNotEmpty());

        mockMvc.perform(post("/api/v1/cart/items").with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addBody(second, 1)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.itemCount").value(3));

        mockMvc.perform(post("/api/v1/cart/items").with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addBody(first, 3)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.itemCount").value(6));

        mockMvc.perform(put("/api/v1/cart/items/{skuId}", first).with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\":4}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.itemCount").value(5));

        // The Redis layout is part of the contract: hash field skuId, value {"quantity":n,"addedAt":...}.
        Map<Object, Object> stored = redisTemplate.opsForHash().entries(KEY);
        assertThat(stored).containsOnlyKeys(first.toString(), second.toString());
        CartEntry entry = EventJson.fromJson(String.valueOf(stored.get(first.toString())), CartEntry.class);
        assertThat(entry.quantity()).isEqualTo(4);
        assertThat(entry.addedAt()).isNotNull();

        mockMvc.perform(delete("/api/v1/cart/items/{skuId}", second).with(JwtTestSupport.customer(USER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.itemCount").value(4));

        mockMvc.perform(delete("/api/v1/cart").with(JwtTestSupport.customer(USER_ID)))
                .andExpect(status().isNoContent());
        mockMvc.perform(get("/api/v1/cart").with(JwtTestSupport.customer(USER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items").isEmpty());
        assertThat(redisTemplate.hasKey(KEY)).isFalse();
    }

    @Test
    void addItemRejectsAnInvalidQuantity() throws Exception {
        mockMvc.perform(post("/api/v1/cart/items").with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addBody(UUID.randomUUID(), 0)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("quantity"));

        mockMvc.perform(post("/api/v1/cart/items").with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\":1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("skuId"));
    }

    @Test
    void addItemRejectsMoreThan99UnitsOfOneSku() throws Exception {
        UUID skuId = UUID.randomUUID();
        mockMvc.perform(post("/api/v1/cart/items").with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addBody(skuId, 99)))
                .andExpect(status().isOk());

        mockMvc.perform(post("/api/v1/cart/items").with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addBody(skuId, 1)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_QUANTITY"));
    }

    @Test
    void addItemRejectsThe51stDistinctSku() throws Exception {
        for (int i = 0; i < CartService.MAX_DISTINCT_SKUS; i++) {
            mockMvc.perform(post("/api/v1/cart/items").with(JwtTestSupport.customer(USER_ID))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(addBody(UUID.randomUUID(), 1)))
                    .andExpect(status().isOk());
        }

        mockMvc.perform(post("/api/v1/cart/items").with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(addBody(UUID.randomUUID(), 1)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("CART_LIMIT_EXCEEDED"));
    }

    @Test
    void updateAndRemoveFailForAnUnknownSku() throws Exception {
        UUID skuId = UUID.randomUUID();
        mockMvc.perform(put("/api/v1/cart/items/{skuId}", skuId).with(JwtTestSupport.customer(USER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"quantity\":1}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CART_ITEM_NOT_FOUND"));

        mockMvc.perform(delete("/api/v1/cart/items/{skuId}", skuId).with(JwtTestSupport.customer(USER_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("CART_ITEM_NOT_FOUND"));
    }

    @Test
    void aMalformedSkuIdIsAValidationError() throws Exception {
        mockMvc.perform(delete("/api/v1/cart/items/not-a-uuid").with(JwtTestSupport.customer(USER_ID)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("skuId"));
    }

    // ---- order.created consumer ----

    @Test
    void orderCreatedRemovesTheOrderedSkusAndIsProcessedOnce() throws Exception {
        UUID ordered = UUID.randomUUID();
        UUID kept = UUID.randomUUID();
        cartService.addItem(USER_ID, ordered, 2);
        cartService.addItem(USER_ID, kept, 1);
        UUID orderId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String envelope = EventJson.toJson(new EventEnvelope<>(eventId, EventTypes.ORDER_CREATED, Instant.now(),
                orderId, 1, null, orderCreated(orderId, ordered, 2)));

        kafkaTemplate.send(Topics.ORDER, orderId.toString(), envelope).get();
        kafkaTemplate.send(Topics.ORDER, orderId.toString(), envelope).get();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(cartService.getCart(USER_ID).items())
                        .extracting(CartItemDto::skuId)
                        .containsExactly(kept));
        assertThat(redisTemplate.hasKey(processedKey(eventId))).isTrue();
    }

    @Test
    void aFailedCleanupIsRetriedAndTheMarkerIsWrittenAfterwards() throws Exception {
        UUID ordered = UUID.randomUUID();
        UUID kept = UUID.randomUUID();
        cartService.addItem(USER_ID, ordered, 2);
        cartService.addItem(USER_ID, kept, 1);
        UUID orderId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String envelope = EventJson.toJson(new EventEnvelope<>(eventId, EventTypes.ORDER_CREATED, Instant.now(),
                orderId, 1, null, orderCreated(orderId, ordered, 2)));

        // The first attempt of the consumer fails in the middle of the cleanup. No marker may exist at
        // that moment: the redelivery has to be processed again instead of being taken for a duplicate.
        doAnswer(invocation -> {
            assertThat(redisTemplate.hasKey(processedKey(eventId))).isFalse();
            throw new RedisSystemException("redis is down",
                    new IllegalStateException("connection reset"));
        }).doCallRealMethod().when(cartService).removeOrderedItems(eq(USER_ID), any());

        kafkaTemplate.send(Topics.ORDER, orderId.toString(), envelope).get();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(cartService.getCart(USER_ID).items())
                        .extracting(CartItemDto::skuId)
                        .containsExactly(kept));
        assertThat(redisTemplate.hasKey(processedKey(eventId))).isTrue();
        verify(cartService, atLeast(2)).removeOrderedItems(eq(USER_ID), any());
    }

    @Test
    void anUnknownEventTypeIsIgnored() throws Exception {
        UUID skuId = UUID.randomUUID();
        cartService.addItem(USER_ID, skuId, 1);
        UUID orderId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String envelope = EventJson.toJson(new EventEnvelope<>(eventId, EventTypes.ORDER_PAID, Instant.now(),
                orderId, 1, null, Map.of("orderId", orderId.toString())));

        kafkaTemplate.send(Topics.ORDER, orderId.toString(), envelope).get();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(redisTemplate.hasKey(processedKey(eventId))).isTrue());
        assertThat(cartService.getCart(USER_ID).items()).extracting(CartItemDto::skuId).containsExactly(skuId);
    }

    @Test
    void aRecordThatIsNotAnEnvelopeDoesNotBlockTheConsumer() throws Exception {
        UUID skuId = UUID.randomUUID();
        cartService.addItem(USER_ID, skuId, 1);
        UUID orderId = UUID.randomUUID();

        kafkaTemplate.send(Topics.ORDER, orderId.toString(),
                orderId + ":{\"eventId\":\"" + UUID.randomUUID() + "\"}").get();
        kafkaTemplate.send(Topics.ORDER, orderId.toString(), EventJson.toJson(new EventEnvelope<>(UUID.randomUUID(),
                EventTypes.ORDER_CREATED, Instant.now(), orderId, 1, null, orderCreated(orderId, skuId, 1)))).get();

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(cartService.getCart(USER_ID).items()).isEmpty());
    }

    private static String processedKey(UUID eventId) {
        return "ecom:processed:" + OrderEventListener.GROUP + ":" + eventId;
    }

    private static String addBody(UUID skuId, int quantity) {
        return "{\"skuId\":\"%s\",\"quantity\":%d}".formatted(skuId, quantity);
    }

    private static Events.OrderCreated orderCreated(UUID orderId, UUID skuId, int quantity) {
        Events.OrderItem item = new Events.OrderItem(skuId, UUID.randomUUID(), "Product", "SKU-CODE", Map.of(),
                null, 1000, quantity, 0, 1000L * quantity);
        Address address = new Address("Recipient", "13800000000", "Province", "City", "District", "Detail", "000000");
        return new Events.OrderCreated(orderId, "ORD20261229ABCDEF", USER_ID, List.of(item), 1000L * quantity, 0,
                1000L * quantity, "CNY", null, address, Instant.now().plusSeconds(1800));
    }
}
