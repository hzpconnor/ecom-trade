package com.xinxi.ecom.payment.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.DownstreamException;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class DownstreamCallsTest {

    @Test
    void aBusinessAnswerOfOrderServiceIsNotAFailure() {
        assertThat(DownstreamCalls.isBusinessFailure(new DownstreamException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND",
                "Not found", "no such order", "order-service"))).isTrue();
        assertThat(DownstreamCalls.isBusinessFailure(new DownstreamException(HttpStatus.CONFLICT, "ORDER_NOT_PAYABLE",
                "Conflict", "already paid", "order-service"))).isTrue();
        assertThat(DownstreamCalls.isBusinessFailure(ApiException.notFound("PAYMENT_NOT_FOUND", "no such payment")))
                .isTrue();
        assertThat(DownstreamCalls.isBusinessFailure(ApiException.badRequest("VALIDATION_ERROR", "invalid")))
                .isTrue();
    }

    @Test
    void aServerErrorOrATransportFailureIsAFailure() {
        assertThat(DownstreamCalls.isBusinessFailure(new DownstreamException(HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR", "Boom", "boom", "order-service"))).isFalse();
        assertThat(DownstreamCalls.isBusinessFailure(new DownstreamException(HttpStatus.SERVICE_UNAVAILABLE,
                "DOWNSTREAM_UNAVAILABLE", "Unavailable", "down", "order-service"))).isFalse();
        assertThat(DownstreamCalls.isBusinessFailure(ApiException.serviceUnavailable("order-service is unavailable")))
                .isFalse();
        assertThat(DownstreamCalls.isBusinessFailure(new IOException("connection reset"))).isFalse();
        assertThat(DownstreamCalls.isBusinessFailure(new IllegalStateException("boom"))).isFalse();
    }

    @Test
    void mapKeepsADownstreamProblemAndTurnsEverythingElseIntoServiceUnavailable() {
        DownstreamException notFound = new DownstreamException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Not found",
                "no such order", "order-service");
        assertThat(DownstreamCalls.map("order-service", notFound)).isSameAs(notFound);

        ApiException forbidden = ApiException.forbidden("Order belongs to another user");
        assertThat(DownstreamCalls.map("order-service", forbidden)).isSameAs(forbidden);

        RuntimeException unavailable = DownstreamCalls.map("order-service", new IOException("connection reset"));
        assertThat(unavailable).isInstanceOf(ApiException.class);
        assertThat(((ApiException) unavailable).code()).isEqualTo("DOWNSTREAM_UNAVAILABLE");
        assertThat(((ApiException) unavailable).status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
