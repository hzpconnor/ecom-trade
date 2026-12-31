package com.xinxi.ecom.order.config;

import com.xinxi.ecom.order.client.DownstreamCalls;
import io.github.resilience4j.common.circuitbreaker.configuration.CircuitBreakerConfigCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Circuit breaker settings of the {@code @CircuitBreaker} annotations of the downstream gateway. The
 * thresholds stay in {@code application.yaml} ({@code resilience4j.circuitbreaker.configs.default});
 * this configuration adds what properties cannot express: a business answer of a downstream service
 * is not a failure of that service and must never open a circuit, so that a burst of ordinary
 * rejections (out of stock, price unavailable, coupon not applicable) keeps answering with the
 * business error instead of 503 DOWNSTREAM_UNAVAILABLE.
 */
@Configuration
public class ResilienceConfig {

    /**
     * Customizes the {@code default} configuration, which is the configuration of every circuit
     * breaker the annotations create in the resilience4j registry.
     */
    @Bean
    public CircuitBreakerConfigCustomizer businessAnswersAreNotFailures() {
        return CircuitBreakerConfigCustomizer.of("default",
                builder -> builder.ignoreException(DownstreamCalls::isBusinessFailure));
    }
}
