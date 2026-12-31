package com.xinxi.ecom.cart.config;

import com.xinxi.ecom.commons.outbox.ProcessedEventStore;
import java.time.Duration;
import java.util.UUID;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * Consumer idempotency markers of cart-service in Redis, under {@code ecom:processed:<group>:<eventId>}
 * with the lifetime of {@code ecom.cart.processed-event-ttl}: the layout of the shared
 * {@code RedisProcessedEventStore} of ecom-commons.
 *
 * <p>The shared store writes the marker and cannot read it. cart-service has no transaction that could
 * hold the marker and the cart cleanup together, so a consumer has to apply the side effect first:
 * {@link #isProcessed} only reads and {@link #tryMarkProcessed} writes afterwards, so a cleanup that
 * fails leaves no marker behind that would make the redelivery look like a duplicate.
 */
public class CartProcessedEventStore implements ProcessedEventStore {

    private static final String KEY_PREFIX = "ecom:processed:";

    private final StringRedisTemplate redisTemplate;
    private final Duration ttl;

    public CartProcessedEventStore(StringRedisTemplate redisTemplate, Duration ttl) {
        this.redisTemplate = redisTemplate;
        this.ttl = ttl;
    }

    /**
     * @return true when the event was already processed; nothing is written
     */
    public boolean isProcessed(String consumerGroup, UUID eventId) {
        return Boolean.TRUE.equals(redisTemplate.hasKey(key(consumerGroup, eventId)));
    }

    @Override
    public boolean tryMarkProcessed(String consumerGroup, UUID eventId) {
        return Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(key(consumerGroup, eventId), "1", ttl));
    }

    private static String key(String consumerGroup, UUID eventId) {
        return KEY_PREFIX + consumerGroup + ":" + eventId;
    }
}
