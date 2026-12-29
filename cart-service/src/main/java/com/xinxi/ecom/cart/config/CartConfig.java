package com.xinxi.ecom.cart.config;

import com.xinxi.ecom.commons.outbox.ProcessedEventStore;
import com.xinxi.ecom.commons.outbox.RedisProcessedEventStore;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * cart-service has no relational database, so the JDBC based {@code ProcessedEventStore} of
 * ecom-commons is not available and the Redis variant is declared here.
 */
@Configuration
public class CartConfig {

    @Bean
    public ProcessedEventStore processedEventStore(StringRedisTemplate redisTemplate,
            @Value("${ecom.cart.processed-event-ttl:7d}") Duration ttl) {
        return new RedisProcessedEventStore(redisTemplate, ttl);
    }
}
