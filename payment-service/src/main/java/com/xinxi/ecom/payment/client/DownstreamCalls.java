package com.xinxi.ecom.payment.client;

import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.DownstreamException;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Exception mapping of the circuit breaker fallback. A 4xx answer of order-service keeps its own
 * status and code; anything else (connection failure, timeout, open circuit) becomes
 * 503 DOWNSTREAM_UNAVAILABLE as required by ecom-contracts/conventions.md.
 */
public final class DownstreamCalls {

    private static final Logger log = LoggerFactory.getLogger(DownstreamCalls.class);

    private DownstreamCalls() {
    }

    public static RuntimeException map(String downstream, Throwable throwable) {
        Throwable cause = throwable;
        while ((cause instanceof ExecutionException || cause instanceof CompletionException
                || cause instanceof UndeclaredThrowableException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (cause instanceof DownstreamException downstreamException) {
            return downstreamException;
        }
        if (cause instanceof ApiException apiException) {
            return apiException;
        }
        log.warn("Call to {} failed: {}", downstream, cause.toString());
        return ApiException.serviceUnavailable(downstream + " is unavailable");
    }
}
