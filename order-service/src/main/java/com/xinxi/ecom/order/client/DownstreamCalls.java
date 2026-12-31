package com.xinxi.ecom.order.client;

import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.DownstreamException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.lang.reflect.UndeclaredThrowableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Exception mapping of the circuit breaker fallbacks. A 4xx answer of a downstream service keeps its
 * own status and code; anything else (connection failure, timeout, open circuit) becomes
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

    /**
     * A business answer of a downstream service (4xx problem+json, and the {@link ApiException} the
     * gateway derives from it) describes the state of the request and not the health of the service:
     * an unknown address or a coupon that cannot be applied must never open a circuit. A 5xx answer,
     * a timeout and a connection failure still count as a failure.
     */
    public static boolean isBusinessFailure(Throwable throwable) {
        if (throwable instanceof ApiException apiException) {
            return apiException.status().is4xxClientError();
        }
        if (throwable instanceof DownstreamException downstreamException) {
            return downstreamException.status().is4xxClientError();
        }
        return false;
    }
}
