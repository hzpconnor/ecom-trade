package com.xinxi.ecom.order.client;

import static org.assertj.core.api.Assertions.assertThat;

import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.DownstreamException;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

class DownstreamCallsTest {

    @Test
    void aBusinessAnswerOfADownstreamServiceIsNotAFailure() {
        assertThat(DownstreamCalls.isBusinessFailure(new DownstreamException(HttpStatus.NOT_FOUND, "ADDRESS_NOT_FOUND",
                "Not found", "no such address", "user-service"))).isTrue();
        assertThat(DownstreamCalls.isBusinessFailure(new DownstreamException(HttpStatus.CONFLICT,
                "COUPON_RESERVED_BY_OTHER_ORDER", "Conflict", "taken", "promotion-service"))).isTrue();
        assertThat(DownstreamCalls.isBusinessFailure(ApiException.notFound("ADDRESS_NOT_FOUND", "no such address")))
                .isTrue();
        assertThat(DownstreamCalls.isBusinessFailure(ApiException.conflict("COUPON_NOT_APPLICABLE", "not applicable")))
                .isTrue();
        assertThat(DownstreamCalls.isBusinessFailure(ApiException.badRequest("VALIDATION_ERROR", "invalid")))
                .isTrue();
    }

    @Test
    void aServerErrorOrATransportFailureIsAFailure() {
        assertThat(DownstreamCalls.isBusinessFailure(new DownstreamException(HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR", "Boom", "boom", "promotion-service"))).isFalse();
        assertThat(DownstreamCalls.isBusinessFailure(new DownstreamException(HttpStatus.SERVICE_UNAVAILABLE,
                "DOWNSTREAM_UNAVAILABLE", "Unavailable", "down", "promotion-service"))).isFalse();
        assertThat(DownstreamCalls.isBusinessFailure(
                ApiException.serviceUnavailable("promotion-service is unavailable"))).isFalse();
        assertThat(DownstreamCalls.isBusinessFailure(new IOException("connection reset"))).isFalse();
        assertThat(DownstreamCalls.isBusinessFailure(new IllegalStateException("boom"))).isFalse();
    }

    @Test
    void mapKeepsADownstreamProblemAndTurnsEverythingElseIntoServiceUnavailable() {
        DownstreamException notFound = new DownstreamException(HttpStatus.NOT_FOUND, "ADDRESS_NOT_FOUND", "Not found",
                "no such address", "user-service");
        assertThat(DownstreamCalls.map("user-service", notFound)).isSameAs(notFound);

        ApiException coupon = ApiException.conflict("COUPON_NOT_APPLICABLE", "not applicable");
        assertThat(DownstreamCalls.map("promotion-service", coupon)).isSameAs(coupon);

        RuntimeException unavailable = DownstreamCalls.map("promotion-service", new IOException("connection reset"));
        assertThat(unavailable).isInstanceOf(ApiException.class);
        assertThat(((ApiException) unavailable).code()).isEqualTo("DOWNSTREAM_UNAVAILABLE");
        assertThat(((ApiException) unavailable).status()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }
}
