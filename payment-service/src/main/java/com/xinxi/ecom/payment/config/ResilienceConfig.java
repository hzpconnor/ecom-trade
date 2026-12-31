package com.xinxi.ecom.payment.config;

import com.xinxi.ecom.payment.client.DownstreamCalls;
import io.github.resilience4j.common.circuitbreaker.configuration.CircuitBreakerConfigCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Circuit breaker settings of the {@code @CircuitBreaker} annotation of the downstream gateway. The
 * thresholds stay in {@code application.yaml} ({@code resilience4j.circuitbreaker.configs.default});
 * this configuration adds what properties cannot express: a business answer of order-service (an
 * unknown order, an order of another user) is not a failure of the service and must never open the
 * circuit, so that ordinary rejections keep their own status instead of turning into
 * 503 DOWNSTREAM_UNAVAILABLE.
 */
@Configuration
public class ResilienceConfig {

    /**
     * Customizes the {@code default} configuration, which is the configuration of the circuit breaker
     * the annotation creates in the resilience4j registry.
     */
    @Bean
    public CircuitBreakerConfigCustomizer businessAnswersAreNotFailures() {
        return CircuitBreakerConfigCustomizer.of("default",
                builder -> builder.ignoreException(DownstreamCalls::isBusinessFailure));
    }
}
