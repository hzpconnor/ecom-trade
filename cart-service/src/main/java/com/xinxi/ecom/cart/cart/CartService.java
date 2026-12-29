package com.xinxi.ecom.cart.cart;

import com.xinxi.ecom.commons.json.EventJson;
import com.xinxi.ecom.commons.web.ApiException;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

/**
 * Cart storage: Redis hash {@code ecom:cart:{userId}} with the SKU id as field and
 * {@code {"quantity":2,"addedAt":"..."}} as value (ecom-contracts/topology.md).
 *
 * <p>Every mutation is a read-modify-write of a single user's hash, which is enough for the
 * functional verification environment; two concurrent writes of the same user can lose one update.
 */
@Service
public class CartService {

    public static final String KEY_PREFIX = "ecom:cart:";
    public static final int MAX_DISTINCT_SKUS = 50;
    public static final int MAX_UNITS_PER_SKU = 99;

    private static final Logger log = LoggerFactory.getLogger(CartService.class);

    private final StringRedisTemplate redisTemplate;

    public CartService(StringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    public CartDto getCart(UUID userId) {
        return toDto(read(userId));
    }

    public CartDto addItem(UUID userId, UUID skuId, int quantity) {
        Map<UUID, CartEntry> entries = read(userId);
        CartEntry existing = entries.get(skuId);
        int target = (existing == null ? 0 : existing.quantity()) + quantity;
        if (target > MAX_UNITS_PER_SKU) {
            throw ApiException.badRequest("INVALID_QUANTITY",
                    "SKU " + skuId + " would hold " + target + " units, at most " + MAX_UNITS_PER_SKU + " are allowed");
        }
        if (existing == null && entries.size() >= MAX_DISTINCT_SKUS) {
            throw ApiException.conflict("CART_LIMIT_EXCEEDED",
                    "The cart already holds the maximum of " + MAX_DISTINCT_SKUS + " distinct SKUs");
        }
        Instant addedAt = existing == null ? now() : existing.addedAt();
        CartEntry entry = new CartEntry(target, addedAt);
        hash().put(key(userId), skuId.toString(), EventJson.toJson(entry));
        entries.put(skuId, entry);
        return toDto(entries);
    }

    public CartDto updateItem(UUID userId, UUID skuId, int quantity) {
        Map<UUID, CartEntry> entries = read(userId);
        CartEntry existing = entries.get(skuId);
        if (existing == null) {
            throw itemNotFound(skuId);
        }
        CartEntry entry = new CartEntry(quantity, existing.addedAt());
        hash().put(key(userId), skuId.toString(), EventJson.toJson(entry));
        entries.put(skuId, entry);
        return toDto(entries);
    }

    public CartDto removeItem(UUID userId, UUID skuId) {
        Map<UUID, CartEntry> entries = read(userId);
        if (!entries.containsKey(skuId)) {
            throw itemNotFound(skuId);
        }
        hash().delete(key(userId), skuId.toString());
        entries.remove(skuId);
        return toDto(entries);
    }

    public void clear(UUID userId) {
        redisTemplate.delete(key(userId));
    }

    /**
     * Removes the ordered SKUs from the cart of the user; used by the {@code order.created} consumer.
     */
    public void removeOrderedItems(UUID userId, Collection<UUID> skuIds) {
        if (userId == null || skuIds == null || skuIds.isEmpty()) {
            return;
        }
        Object[] fields = skuIds.stream().map(UUID::toString).toArray();
        Long removed = hash().delete(key(userId), fields);
        log.debug("Removed {} of {} ordered SKUs from the cart of user {}", removed, fields.length, userId);
    }

    static String key(UUID userId) {
        return KEY_PREFIX + userId;
    }

    private HashOperations<String, Object, Object> hash() {
        return redisTemplate.opsForHash();
    }

    private Map<UUID, CartEntry> read(UUID userId) {
        Map<Object, Object> raw = hash().entries(key(userId));
        Map<UUID, CartEntry> entries = new LinkedHashMap<>();
        raw.forEach((field, value) -> {
            try {
                entries.put(UUID.fromString(String.valueOf(field)),
                        EventJson.fromJson(String.valueOf(value), CartEntry.class));
            } catch (RuntimeException e) {
                log.error("Ignoring unreadable cart entry '{}' of user {}", field, userId, e);
            }
        });
        return entries;
    }

    private static CartDto toDto(Map<UUID, CartEntry> entries) {
        List<CartItemDto> items = entries.entrySet().stream()
                .map(entry -> new CartItemDto(entry.getKey(), entry.getValue().quantity(), entry.getValue().addedAt()))
                .sorted(Comparator.comparing(CartItemDto::addedAt).thenComparing(CartItemDto::skuId))
                .toList();
        int itemCount = items.stream().mapToInt(CartItemDto::quantity).sum();
        Instant updatedAt = items.stream().map(CartItemDto::addedAt).max(Comparator.naturalOrder()).orElse(null);
        return new CartDto(items, itemCount, updatedAt);
    }

    private static ApiException itemNotFound(UUID skuId) {
        return ApiException.notFound("CART_ITEM_NOT_FOUND", "SKU " + skuId + " is not in the cart");
    }

    private static Instant now() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS);
    }
}
