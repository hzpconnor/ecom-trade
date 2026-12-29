package com.xinxi.ecom.order.config;

import com.xinxi.ecom.commons.feign.JwtPropagationRequestInterceptor;
import com.xinxi.ecom.commons.web.RequestIdFilter;
import feign.RequestInterceptor;
import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Correlation of the downstream calls (ecom-contracts/conventions.md): the caller X-Request-Id is
 * forwarded to every downstream service.
 *
 * <p>The shared FeignAutoConfiguration declares the JWT interceptor only when the context has no
 * RequestInterceptor bean, so the JWT interceptor is declared here as well; Feign applies both.
 */
@Configuration
public class FeignCorrelationConfig {

    @Bean
    public RequestInterceptor ecomJwtPropagationInterceptor() {
        return new JwtPropagationRequestInterceptor();
    }

    @Bean
    public RequestInterceptor ecomRequestIdPropagationInterceptor() {
        return template -> {
            String requestId = MDC.get(RequestIdFilter.MDC_KEY);
            if (requestId != null && !requestId.isBlank()) {
                template.header(RequestIdFilter.HEADER, requestId);
            }
        };
    }
}
