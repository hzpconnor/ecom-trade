package com.xinxi.ecom.cart.cart;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;

import com.xinxi.ecom.commons.json.EventJson;
import com.xinxi.ecom.commons.web.ApiException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;

@ExtendWith(MockitoExtension.class)
class CartServiceTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final String KEY = CartService.KEY_PREFIX + USER_ID;
    private static final Instant ADDED_AT = Instant.parse("2026-12-29T12:00:00Z");

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private HashOperations<String, Object, Object> hashOperations;

    private CartService cartService;

    @BeforeEach
    void setUp() {
        cartService = new CartService(redisTemplate);
    }

    @Test
    void addItemStoresANewEntryOnAnEmptyCart() {
        UUID skuId = UUID.randomUUID();
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(Map.of());

        CartDto cart = cartService.addItem(USER_ID, skuId, 2);

        assertThat(cart.items()).hasSize(1);
        assertThat(cart.itemCount()).isEqualTo(2);
        assertThat(cart.updatedAt()).isNotNull();
        assertThat(writtenEntry(skuId).quantity()).isEqualTo(2);
    }

    @Test
    void addItemIncreasesTheQuantityAndKeepsAddedAt() {
        UUID skuId = UUID.randomUUID();
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(entries(Map.of(skuId, new CartEntry(2, ADDED_AT))));

        CartDto cart = cartService.addItem(USER_ID, skuId, 3);

        assertThat(cart.items()).singleElement()
                .satisfies(item -> {
                    assertThat(item.skuId()).isEqualTo(skuId);
                    assertThat(item.quantity()).isEqualTo(5);
                    assertThat(item.addedAt()).isEqualTo(ADDED_AT);
                });
        CartEntry written = writtenEntry(skuId);
        assertThat(written.quantity()).isEqualTo(5);
        assertThat(written.addedAt()).isEqualTo(ADDED_AT);
    }

    @Test
    void addItemRejectsMoreThan99UnitsPerSku() {
        UUID skuId = UUID.randomUUID();
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(entries(Map.of(skuId, new CartEntry(98, ADDED_AT))));

        assertThatThrownBy(() -> cartService.addItem(USER_ID, skuId, 2))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("INVALID_QUANTITY");
        then(hashOperations).should(never()).put(any(), any(), any());
    }

    @Test
    void addItemRejectsThe51stDistinctSku() {
        Map<UUID, CartEntry> existing = new LinkedHashMap<>();
        for (int i = 0; i < CartService.MAX_DISTINCT_SKUS; i++) {
            existing.put(UUID.randomUUID(), new CartEntry(1, ADDED_AT));
        }
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(entries(existing));

        assertThatThrownBy(() -> cartService.addItem(USER_ID, UUID.randomUUID(), 1))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("CART_LIMIT_EXCEEDED");
    }

    @Test
    void addItemIsStillAllowedForAKnownSkuAtTheDistinctLimit() {
        Map<UUID, CartEntry> existing = new LinkedHashMap<>();
        UUID known = UUID.randomUUID();
        existing.put(known, new CartEntry(1, ADDED_AT));
        for (int i = 1; i < CartService.MAX_DISTINCT_SKUS; i++) {
            existing.put(UUID.randomUUID(), new CartEntry(1, ADDED_AT));
        }
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(entries(existing));

        CartDto cart = cartService.addItem(USER_ID, known, 1);

        assertThat(cart.items()).hasSize(CartService.MAX_DISTINCT_SKUS);
        assertThat(writtenEntry(known).quantity()).isEqualTo(2);
    }

    @Test
    void updateItemSetsTheAbsoluteQuantity() {
        UUID skuId = UUID.randomUUID();
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(entries(Map.of(skuId, new CartEntry(2, ADDED_AT))));

        CartDto cart = cartService.updateItem(USER_ID, skuId, 7);

        assertThat(cart.itemCount()).isEqualTo(7);
        CartEntry written = writtenEntry(skuId);
        assertThat(written.quantity()).isEqualTo(7);
        assertThat(written.addedAt()).isEqualTo(ADDED_AT);
    }

    @Test
    void updateItemFailsWhenTheSkuIsNotInTheCart() {
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(Map.of());

        assertThatThrownBy(() -> cartService.updateItem(USER_ID, UUID.randomUUID(), 1))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("CART_ITEM_NOT_FOUND");
    }

    @Test
    void removeItemDeletesTheField() {
        UUID skuId = UUID.randomUUID();
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(entries(Map.of(skuId, new CartEntry(2, ADDED_AT))));

        CartDto cart = cartService.removeItem(USER_ID, skuId);

        assertThat(cart.items()).isEmpty();
        then(hashOperations).should().delete(KEY, skuId.toString());
    }

    @Test
    void removeItemFailsWhenTheSkuIsNotInTheCart() {
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(Map.of());

        assertThatThrownBy(() -> cartService.removeItem(USER_ID, UUID.randomUUID()))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("CART_ITEM_NOT_FOUND");
    }

    @Test
    void clearDeletesTheWholeKey() {
        cartService.clear(USER_ID);

        then(redisTemplate).should().delete(KEY);
    }

    @Test
    void removeOrderedItemsDeletesOnlyTheOrderedFields() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        given(redisTemplate.opsForHash()).willReturn(hashOperations);

        cartService.removeOrderedItems(USER_ID, List.of(first, second));

        then(hashOperations).should().delete(KEY, first.toString(), second.toString());
    }

    @Test
    void unreadableEntriesAreIgnored() {
        UUID good = UUID.randomUUID();
        Map<Object, Object> raw = new LinkedHashMap<>();
        raw.put(good.toString(), EventJson.toJson(new CartEntry(3, ADDED_AT)));
        raw.put("not-a-uuid", "{\"quantity\":1}");
        raw.put(UUID.randomUUID().toString(), "not json");
        given(redisTemplate.opsForHash()).willReturn(hashOperations);
        given(hashOperations.entries(KEY)).willReturn(raw);

        CartDto cart = cartService.getCart(USER_ID);

        assertThat(cart.items()).singleElement().satisfies(item -> assertThat(item.skuId()).isEqualTo(good));
        assertThat(cart.itemCount()).isEqualTo(3);
    }

    private CartEntry writtenEntry(UUID skuId) {
        ArgumentCaptor<Object> value = ArgumentCaptor.forClass(Object.class);
        then(hashOperations).should().put(eq(KEY), eq(skuId.toString()), value.capture());
        return EventJson.fromJson(String.valueOf(value.getValue()), CartEntry.class);
    }

    private static Map<Object, Object> entries(Map<UUID, CartEntry> entries) {
        Map<Object, Object> raw = new LinkedHashMap<>();
        entries.forEach((skuId, entry) -> raw.put(skuId.toString(), EventJson.toJson(entry)));
        return raw;
    }
}
