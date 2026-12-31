package com.xinxi.ecom.payment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.xinxi.ecom.commons.event.EventEnvelope;
import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.json.EventJson;
import com.xinxi.ecom.commons.test.AbstractInfraIT;
import com.xinxi.ecom.commons.test.JwtTestSupport;
import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.DownstreamException;
import com.xinxi.ecom.payment.client.InternalOrderDto;
import com.xinxi.ecom.payment.client.InternalOrderItem;
import com.xinxi.ecom.payment.event.OrderEventListener;
import com.xinxi.ecom.payment.payment.PaymentRepository;
import com.xinxi.ecom.payment.payment.PaymentStatus;
import com.xinxi.ecom.payment.service.PaymentExpiryScheduler;
import com.xinxi.ecom.payment.support.StubServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import tools.jackson.databind.JsonNode;

/**
 * payment-service against embedded PostgreSQL and Kafka. order-service is replaced by a loopback HTTP
 * stub, so the real Feign client, the circuit breaker fallback and the problem+json error decoder
 * are part of the test. Every test uses its own order ids: the database is shared by all tests.
 */
@SpringBootTest
@AutoConfigureMockMvc
class PaymentServiceIT extends AbstractInfraIT {

    private static final UUID CUSTOMER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID OTHER_CUSTOMER_ID = UUID.fromString("99999999-9999-4999-8999-999999999999");
    private static final UUID ADMIN_ID = UUID.fromString("88888888-8888-4888-8888-888888888888");
    private static final long AMOUNT = 999800L;

    private static final String INTERNAL_ORDER = "/internal/v1/orders/{orderId}";

    private static final StubServer ORDER_SERVICE = new StubServer();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private PaymentRepository paymentRepository;

    @Autowired
    private PaymentExpiryScheduler expiryScheduler;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @DynamicPropertySource
    static void orderServiceProperties(DynamicPropertyRegistry registry) {
        registry.add("ecom.clients.order-service.url", ORDER_SERVICE::url);
    }

    @AfterAll
    static void stopOrderService() {
        ORDER_SERVICE.close();
    }

    @BeforeEach
    void stubOrderService() {
        circuitBreakerRegistry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        ORDER_SERVICE.reset();
        ORDER_SERVICE.onProblem("GET", INTERNAL_ORDER, 404, "ORDER_NOT_FOUND", "no such order");
    }

    // ---- create ----

    @Test
    void createRequiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/v1/payments")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void createValidatesTheRequest() throws Exception {
        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("orderId"));

        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"not-a-uuid\"}"))
                .andExpect(status().isBadRequest());
        assertThat(ORDER_SERVICE.requestCount("GET", INTERNAL_ORDER)).isZero();
    }

    @Test
    void createVerifiesTheOrderAndEmitsPaymentCreated() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        Instant before = Instant.now();
        String body = mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("X-Request-Id", "payment-it-correlation")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Request-Id", "payment-it-correlation"))
                .andExpect(jsonPath("$.paymentId").isNotEmpty())
                .andExpect(jsonPath("$.orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.userId").value(CUSTOMER_ID.toString()))
                .andExpect(jsonPath("$.amountCents").value(AMOUNT))
                .andExpect(jsonPath("$.currency").value("CNY"))
                .andExpect(jsonPath("$.method").value("SIMULATED"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.attemptNo").value(1))
                .andExpect(jsonPath("$.cashierPath").isNotEmpty())
                .andExpect(jsonPath("$.expiresAt").isNotEmpty())
                .andExpect(jsonPath("$.completedAt").doesNotExist())
                .andExpect(jsonPath("$.createdAt").isNotEmpty())
                .andReturn().getResponse().getContentAsString();
        JsonNode created = EventJson.mapper().readTree(body);
        UUID paymentId = UUID.fromString(created.path("paymentId").asString());
        assertThat(created.path("cashierPath").asString()).isEqualTo("/pay/" + paymentId);
        assertThat(Instant.parse(created.path("expiresAt").asString()))
                .isBetween(before.plusSeconds(890), Instant.now().plusSeconds(910));

        Events.PaymentCreated event = awaitEvent(paymentId, EventTypes.PAYMENT_CREATED,
                Events.PaymentCreated.class);
        assertThat(event.paymentId()).isEqualTo(paymentId);
        assertThat(event.orderId()).isEqualTo(orderId);
        assertThat(event.userId()).isEqualTo(CUSTOMER_ID);
        assertThat(event.amountCents()).isEqualTo(AMOUNT);
        assertThat(event.attemptNo()).isEqualTo(1);
        StubServer.Request verification = ORDER_SERVICE.requests("GET", orderPath(orderId)).get(0);
        assertThat(verification.requestId()).isEqualTo("payment-it-correlation");
        assertThat(verification.authorization()).startsWith("Bearer ");
    }

    @Test
    void createIsIdempotentWhileAPendingPaymentExists() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID first = createPayment(CUSTOMER_ID, orderId);
        String second = mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.paymentId").value(first.toString()))
                .andExpect(jsonPath("$.attemptNo").value(1))
                .andReturn().getResponse().getContentAsString();

        assertThat(EventJson.mapper().readTree(second).path("paymentId").asString()).isEqualTo(first.toString());
        assertThat(jdbcTemplate.queryForObject("select count(*) from payments where order_id = ?", Integer.class,
                orderId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select count(*) from outbox_events where aggregate_id = ?",
                Integer.class, first)).isEqualTo(1);
    }

    @Test
    void createStartsANewAttemptAfterAFailedPayment() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID first = createPayment(CUSTOMER_ID, orderId);
        simulate(CUSTOMER_ID, false, first, "FAILURE", "card declined")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.completedAt").isNotEmpty());

        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.attemptNo").value(2))
                .andExpect(jsonPath("$.status").value("PENDING"));

        mockMvc.perform(get("/api/v1/payments/order/{orderId}", orderId).with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].attemptNo").value(2))
                .andExpect(jsonPath("$[0].status").value("PENDING"))
                .andExpect(jsonPath("$[1].attemptNo").value(1))
                .andExpect(jsonPath("$[1].status").value("FAILED"));
    }

    @Test
    void createStartsANewAttemptAfterAnExpiredPayment() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID first = createPayment(CUSTOMER_ID, orderId);
        jdbcTemplate.update("update payments set expires_at = now() - interval '1 minute' where id = ?", first);

        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.attemptNo").value(2))
                .andExpect(jsonPath("$.status").value("PENDING"));

        assertThat(paymentRepository.findById(first).orElseThrow().getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        assertThat(jdbcTemplate.queryForObject("select count(*) from payments where order_id = ? and status = "
                + "'PENDING'", Integer.class, orderId)).isEqualTo(1);
    }

    @Test
    void createRejectsOrdersThatCannotBePaid() throws Exception {
        UUID foreignOrder = stubOrder(OTHER_CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + foreignOrder + "\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        UUID paidOrder = stubOrder(CUSTOMER_ID, "PAID", AMOUNT);
        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + paidOrder + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_PAYABLE"));

        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));

        UUID unavailableOrder = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        ORDER_SERVICE.reset();
        ORDER_SERVICE.drop("GET", INTERNAL_ORDER);
        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + unavailableOrder + "\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DOWNSTREAM_UNAVAILABLE"));
        assertThat(jdbcTemplate.queryForObject("select count(*) from payments where order_id in (?, ?, ?)",
                Integer.class, foreignOrder, paidOrder, unavailableOrder)).isZero();
    }

    @Test
    void createRejectsAPendingPaymentWhoseAmountNoLongerMatches() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        createPayment(CUSTOMER_ID, orderId);
        ORDER_SERVICE.set("GET", orderPath(orderId), 200,
                orderJson(orderId, CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT - 100,
                        Instant.now().plus(Duration.ofMinutes(30))));

        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_AMOUNT_MISMATCH"));
    }

    @Test
    void createRejectsAnOrderThatAlreadyExpired() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT, Instant.now().minusSeconds(1));

        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_PAYABLE"));
        assertThat(jdbcTemplate.queryForObject("select count(*) from payments where order_id = ?", Integer.class,
                orderId)).isZero();
    }

    @Test
    void createClampsThePaymentToTheOrderExpiry() throws Exception {
        Instant orderExpiry = Instant.now().plusSeconds(120);
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT, orderExpiry);

        String body = mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        JsonNode created = EventJson.mapper().readTree(body);
        UUID paymentId = UUID.fromString(created.path("paymentId").asString());
        assertThat(Instant.parse(created.path("expiresAt").asString()))
                .isBetween(orderExpiry.minusSeconds(1), orderExpiry.plusSeconds(1));
        assertThat(awaitEvent(paymentId, EventTypes.PAYMENT_CREATED, Events.PaymentCreated.class).expiresAt())
                .isBetween(orderExpiry.minusSeconds(1), orderExpiry.plusSeconds(1));
    }

    // ---- circuit breaker ----

    @Test
    void businessAnswersOfOrderServiceDoNotOpenTheCircuit() throws Exception {
        // Eight unknown orders in a row: five failures are enough to open a circuit with the
        // configured thresholds, so every answer has to stay the business answer of order-service.
        for (int i = 0; i < 8; i++) {
            mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"orderId\":\"" + UUID.randomUUID() + "\"}"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
        }
        assertThat(ORDER_SERVICE.requestCount("GET", INTERNAL_ORDER)).isEqualTo(8);
        CircuitBreaker breaker = circuitBreakerRegistry.circuitBreaker("order-service");
        assertThat(breaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(breaker.getMetrics().getNumberOfFailedCalls()).isZero();

        // A payable order is still verified and paid.
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        createPayment(CUSTOMER_ID, orderId);
    }

    @Test
    void transportFailuresStillOpenTheCircuit() throws Exception {
        ORDER_SERVICE.reset();
        ORDER_SERVICE.drop("GET", INTERNAL_ORDER);
        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"orderId\":\"" + UUID.randomUUID() + "\"}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("DOWNSTREAM_UNAVAILABLE"));
        }
        assertThat(circuitBreakerRegistry.circuitBreaker("order-service").getState())
                .isEqualTo(CircuitBreaker.State.OPEN);

        // The open circuit answers without calling order-service.
        int calls = ORDER_SERVICE.requestCount("GET", INTERNAL_ORDER);
        mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("DOWNSTREAM_UNAVAILABLE"));
        assertThat(ORDER_SERVICE.requestCount("GET", INTERNAL_ORDER)).isEqualTo(calls);
    }

    @Test
    void theCircuitBreakerConfigurationIgnoresBusinessAnswersAndKeepsTheThresholds() {
        CircuitBreakerConfig config = circuitBreakerRegistry.circuitBreaker("order-service")
                .getCircuitBreakerConfig();

        assertThat(config.getIgnoreExceptionPredicate().test(new DownstreamException(HttpStatus.NOT_FOUND,
                "ORDER_NOT_FOUND", "Not found", "no such order", "order-service"))).isTrue();
        assertThat(config.getIgnoreExceptionPredicate()
                .test(ApiException.forbidden("Order belongs to another user"))).isTrue();
        assertThat(config.getIgnoreExceptionPredicate().test(new DownstreamException(HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR", "Boom", "boom", "order-service"))).isFalse();
        assertThat(config.getIgnoreExceptionPredicate().test(new IllegalStateException("boom"))).isFalse();

        assertThat(config.getFailureRateThreshold()).isEqualTo(50.0f);
        assertThat(config.getSlowCallRateThreshold()).isEqualTo(50.0f);
        assertThat(config.getSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(3));
        assertThat(config.getSlidingWindowSize()).isEqualTo(10);
        assertThat(config.getMinimumNumberOfCalls()).isEqualTo(5);
        assertThat(config.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(3);
    }

    // ---- simulate ----

    @Test
    void simulateSuccessEmitsPaymentSucceeded() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);

        simulate(CUSTOMER_ID, false, paymentId, "SUCCESS", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.completedAt").isNotEmpty());

        Events.PaymentSucceeded event = awaitEvent(paymentId, EventTypes.PAYMENT_SUCCEEDED,
                Events.PaymentSucceeded.class);
        assertThat(event.orderId()).isEqualTo(orderId);
        assertThat(event.userId()).isEqualTo(CUSTOMER_ID);
        assertThat(event.amountCents()).isEqualTo(AMOUNT);
        assertThat(event.currency()).isEqualTo("CNY");
        assertThat(event.paidAt()).isNotNull();

        simulate(CUSTOMER_ID, false, paymentId, "SUCCESS", null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_PENDING"));
    }

    @Test
    void simulateFailureAndExpireEmitTheirEvents() throws Exception {
        UUID failedOrder = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID failed = createPayment(CUSTOMER_ID, failedOrder);
        simulate(CUSTOMER_ID, false, failed, "FAILURE", "card declined")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));
        assertThat(awaitEvent(failed, EventTypes.PAYMENT_FAILED, Events.PaymentFailed.class).reason())
                .isEqualTo("card declined");

        UUID expiredOrder = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID expired = createPayment(CUSTOMER_ID, expiredOrder);
        simulate(CUSTOMER_ID, false, expired, "EXPIRE", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("EXPIRED"));
        assertThat(awaitEvent(expired, EventTypes.PAYMENT_EXPIRED, Events.PaymentExpired.class).orderId())
                .isEqualTo(expiredOrder);
    }

    @Test
    void simulateValidatesTheOutcomeAndHidesForeignPayments() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);

        mockMvc.perform(post("/api/v1/payments/{paymentId}/simulate", paymentId)
                        .with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"outcome\":\"MAYBE\"}"))
                .andExpect(status().isBadRequest());
        mockMvc.perform(post("/api/v1/payments/{paymentId}/simulate", paymentId)
                        .with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("outcome"));
        mockMvc.perform(post("/api/v1/payments/{paymentId}/simulate", UUID.randomUUID())
                        .with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"outcome\":\"SUCCESS\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));

        simulate(OTHER_CUSTOMER_ID, false, paymentId, "SUCCESS", null)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
        simulate(ADMIN_ID, true, paymentId, "SUCCESS", null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus())
                .isEqualTo(PaymentStatus.SUCCEEDED);
    }

    @Test
    void simulateFailsForAPaymentThatExpiredInTheMeantime() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);
        jdbcTemplate.update("update payments set expires_at = now() - interval '1 minute' where id = ?", paymentId);

        simulate(CUSTOMER_ID, false, paymentId, "SUCCESS", null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_EXPIRED"));

        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        awaitEvent(paymentId, EventTypes.PAYMENT_EXPIRED, Events.PaymentExpired.class);
        // the expiry itself is final: the payment can no longer be simulated
        simulate(CUSTOMER_ID, false, paymentId, "SUCCESS", null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_PENDING"));
    }

    @Test
    void simulateSuccessIsRefusedWhenTheOrderIsNoLongerPayable() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);
        ORDER_SERVICE.set("GET", orderPath(orderId), 200,
                orderJson(orderId, CUSTOMER_ID, "CANCELLED", AMOUNT, Instant.now().plus(Duration.ofMinutes(30))));

        simulate(CUSTOMER_ID, false, paymentId, "SUCCESS", null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_PAYABLE"));

        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(awaitEvent(paymentId, EventTypes.PAYMENT_FAILED, Events.PaymentFailed.class).reason())
                .isEqualTo("ORDER_NOT_PAYABLE");
        assertThat(jdbcTemplate.queryForObject("select count(*) from outbox_events where aggregate_id = ? and "
                + "event_type = 'payment.succeeded'", Integer.class, paymentId)).isZero();
    }

    @Test
    void simulateSuccessIsRefusedWhenTheOrderExpired() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);
        ORDER_SERVICE.set("GET", orderPath(orderId), 200,
                orderJson(orderId, CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT, Instant.now().minusSeconds(1)));

        simulate(CUSTOMER_ID, false, paymentId, "SUCCESS", null)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_PAYABLE"));

        assertThat(paymentRepository.findById(paymentId).orElseThrow().getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(jdbcTemplate.queryForObject("select count(*) from outbox_events where aggregate_id = ? and "
                + "event_type = 'payment.succeeded'", Integer.class, paymentId)).isZero();
    }

    // ---- reads ----

    @Test
    void getAndListByOrderRespectTheOwner() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);

        mockMvc.perform(get("/api/v1/payments/{paymentId}", paymentId).with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.paymentId").value(paymentId.toString()));
        mockMvc.perform(get("/api/v1/payments/{paymentId}", paymentId)
                        .with(JwtTestSupport.customer(OTHER_CUSTOMER_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
        mockMvc.perform(get("/api/v1/payments/{paymentId}", paymentId).with(JwtTestSupport.admin(ADMIN_ID)))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/payments/{paymentId}", UUID.randomUUID())
                        .with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
        mockMvc.perform(get("/api/v1/payments/{paymentId}", paymentId))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/payments/{paymentId}", "not-a-uuid")
                        .with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        mockMvc.perform(get("/api/v1/payments/order/{orderId}", orderId)
                        .with(JwtTestSupport.customer(OTHER_CUSTOMER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
        mockMvc.perform(get("/api/v1/payments/order/{orderId}", orderId).with(JwtTestSupport.admin(ADMIN_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1));
        mockMvc.perform(get("/api/v1/payments/order/{orderId}", UUID.randomUUID())
                        .with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    // ---- refunds ----

    @Test
    void refundIsTriggeredByTheOrderEvent() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);
        simulate(CUSTOMER_ID, false, paymentId, "SUCCESS", null).andExpect(status().isOk());

        publish(Topics.ORDER, orderId, EventTypes.ORDER_REFUND_REQUESTED,
                refundRequested(orderId, paymentId, "damaged box"));

        Events.PaymentRefunded refunded = awaitEvent(paymentId, EventTypes.PAYMENT_REFUNDED,
                Events.PaymentRefunded.class);
        assertThat(refunded.orderId()).isEqualTo(orderId);
        assertThat(refunded.paymentId()).isEqualTo(paymentId);
        assertThat(refunded.userId()).isEqualTo(CUSTOMER_ID);
        assertThat(refunded.amountCents()).isEqualTo(AMOUNT);
        assertThat(refunded.currency()).isEqualTo("CNY");
        assertThat(refunded.reason()).isEqualTo("damaged box");
        assertThat(refunded.refundedAt()).isNotNull();

        // a second request (new event id) for the same payment is ignored
        UUID secondEventId = publish(Topics.ORDER, orderId, EventTypes.ORDER_REFUND_REQUESTED,
                refundRequested(orderId, paymentId, "damaged box"));
        awaitProcessed(OrderEventListener.GROUP, secondEventId);
        assertThat(jdbcTemplate.queryForObject("select count(*) from refunds where payment_id = ?", Integer.class,
                paymentId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select count(*) from outbox_events where aggregate_id = ? and "
                + "event_type = 'payment.refunded'", Integer.class, paymentId)).isEqualTo(1);
    }

    @Test
    void refundIsIgnoredWithoutASucceededPayment() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);

        UUID eventId = publish(Topics.ORDER, orderId, EventTypes.ORDER_REFUND_REQUESTED,
                refundRequested(orderId, paymentId, "damaged box"));

        awaitProcessed(OrderEventListener.GROUP, eventId);
        assertThat(jdbcTemplate.queryForObject("select count(*) from refunds where payment_id = ?", Integer.class,
                paymentId)).isZero();
        assertThat(jdbcTemplate.queryForObject("select count(*) from outbox_events where aggregate_id = ? and "
                + "event_type = 'payment.refunded'", Integer.class, paymentId)).isZero();
    }

    @Test
    void anUnknownEventTypeIsIgnored() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);

        UUID eventId = publish(Topics.ORDER, orderId, EventTypes.ORDER_PAID,
                new Events.OrderPaid(orderId, "ORD20261229ABCDEF", CUSTOMER_ID, paymentId, AMOUNT, "CNY", null,
                        List.of(), null, Instant.now()));

        awaitProcessed(OrderEventListener.GROUP, eventId);
        assertThat(jdbcTemplate.queryForObject("select count(*) from refunds where payment_id = ?", Integer.class,
                paymentId)).isZero();
    }

    @Test
    void aRecordThatIsNotAnEnvelopeDoesNotBlockTheConsumer() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paymentId = createPayment(CUSTOMER_ID, orderId);
        simulate(CUSTOMER_ID, false, paymentId, "SUCCESS", null).andExpect(status().isOk());

        kafkaTemplate.send(Topics.ORDER, orderId.toString(),
                orderId + ":{\"eventId\":\"" + UUID.randomUUID() + "\"}").get();
        publish(Topics.ORDER, orderId, EventTypes.ORDER_REFUND_REQUESTED,
                refundRequested(orderId, paymentId, "damaged box"));

        awaitEvent(paymentId, EventTypes.PAYMENT_REFUNDED, Events.PaymentRefunded.class);
    }

    // ---- expiry and admin lists ----

    @Test
    void theExpiryTimerExpiresOverduePendingPayments() throws Exception {
        UUID dueOrder = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID notDueOrder = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID due = createPayment(CUSTOMER_ID, dueOrder);
        UUID notDue = createPayment(CUSTOMER_ID, notDueOrder);
        jdbcTemplate.update("update payments set expires_at = now() - interval '1 minute' where id = ?", due);

        expiryScheduler.expireOverduePayments();

        awaitEvent(due, EventTypes.PAYMENT_EXPIRED, Events.PaymentExpired.class);
        assertThat(paymentRepository.findById(due).orElseThrow().getStatus()).isEqualTo(PaymentStatus.EXPIRED);
        assertThat(paymentRepository.findById(notDue).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);
    }

    @Test
    void adminListsPaymentsAndRefunds() throws Exception {
        UUID orderId = stubOrder(CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID foreignOrder = stubOrder(OTHER_CUSTOMER_ID, "AWAITING_PAYMENT", AMOUNT);
        UUID paid = createPayment(CUSTOMER_ID, orderId);
        simulate(CUSTOMER_ID, false, paid, "SUCCESS", null).andExpect(status().isOk());
        createPayment(OTHER_CUSTOMER_ID, foreignOrder);
        publish(Topics.ORDER, orderId, EventTypes.ORDER_REFUND_REQUESTED,
                refundRequested(orderId, paid, "damaged box"));
        awaitEvent(paid, EventTypes.PAYMENT_REFUNDED, Events.PaymentRefunded.class);

        mockMvc.perform(get("/api/v1/admin/payments"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/admin/payments").with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(get("/api/v1/admin/payments").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("status", "SUCCEEDED")
                        .param("orderId", orderId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.items[0].paymentId").value(paid.toString()));
        mockMvc.perform(get("/api/v1/admin/payments").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("userId", OTHER_CUSTOMER_ID.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(foreignOrder.toString()));
        mockMvc.perform(get("/api/v1/admin/payments").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("status", "NOPE"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        mockMvc.perform(get("/api/v1/admin/payments").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("size", "0"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/admin/refunds").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("orderId", orderId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].paymentId").value(paid.toString()))
                .andExpect(jsonPath("$.items[0].orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.items[0].userId").value(CUSTOMER_ID.toString()))
                .andExpect(jsonPath("$.items[0].amountCents").value(AMOUNT))
                .andExpect(jsonPath("$.items[0].reason").value("damaged box"))
                .andExpect(jsonPath("$.items[0].status").value("SUCCEEDED"))
                .andExpect(jsonPath("$.items[0].createdAt").isNotEmpty())
                .andExpect(jsonPath("$.items[0].completedAt").isNotEmpty());
        mockMvc.perform(get("/api/v1/admin/refunds").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("orderId", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
        mockMvc.perform(get("/api/v1/admin/refunds").with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isForbidden());
    }

    // ---- helpers ----

    /**
     * Registers an order in the order-service stub and returns its id.
     */
    private UUID stubOrder(UUID userId, String status, long payableCents) {
        return stubOrder(userId, status, payableCents, Instant.now().plus(Duration.ofMinutes(30)));
    }

    private UUID stubOrder(UUID userId, String status, long payableCents, Instant expiresAt) {
        UUID orderId = UUID.randomUUID();
        ORDER_SERVICE.set("GET", orderPath(orderId), 200, orderJson(orderId, userId, status, payableCents, expiresAt));
        return orderId;
    }

    private UUID createPayment(UUID userId, UUID orderId) throws Exception {
        String body = mockMvc.perform(post("/api/v1/payments").with(JwtTestSupport.user(userId, "customer"))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orderId\":\"" + orderId + "\"}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
        return UUID.fromString(EventJson.mapper().readTree(body).path("paymentId").asString());
    }

    private ResultActions simulate(UUID userId, boolean admin, UUID paymentId, String outcome, String reason)
            throws Exception {
        String body = reason == null ? "{\"outcome\":\"" + outcome + "\"}"
                : "{\"outcome\":\"" + outcome + "\",\"reason\":\"" + reason + "\"}";
        var token = admin ? JwtTestSupport.admin(userId) : JwtTestSupport.customer(userId);
        return mockMvc.perform(post("/api/v1/payments/{paymentId}/simulate", paymentId)
                .with(token)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body));
    }

    private UUID publish(String topic, UUID aggregateId, String eventType, Object payload) throws Exception {
        EventEnvelope<Object> envelope = EventEnvelope.create(eventType, aggregateId, payload, null);
        kafkaTemplate.send(topic, aggregateId.toString(), EventJson.toJson(envelope)).get();
        return envelope.eventId();
    }

    private void awaitProcessed(String group, UUID eventId) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbcTemplate.queryForObject(
                "select count(*) from processed_events where consumer_group = ? and event_id = ?", Integer.class,
                group, eventId)).isEqualTo(1));
    }

    private static <T> T awaitEvent(UUID aggregateId, String eventType, Class<T> type) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            EventEnvelope<JsonNode> event = CaptureConfig.RECEIVED.poll(500, TimeUnit.MILLISECONDS);
            if (event != null && aggregateId.equals(event.aggregateId()) && eventType.equals(event.eventType())) {
                return event.payloadAs(type);
            }
        }
        throw new AssertionError("No " + eventType + " event for " + aggregateId);
    }

    private static Events.OrderRefundRequested refundRequested(UUID orderId, UUID paymentId, String reason) {
        return new Events.OrderRefundRequested(orderId, "ORD20261229ABCDEF", CUSTOMER_ID, paymentId, AMOUNT, "CNY",
                reason, Instant.now());
    }

    private static String orderPath(UUID orderId) {
        return "/internal/v1/orders/" + orderId;
    }

    private static String orderJson(UUID orderId, UUID userId, String status, long payableCents, Instant expiresAt) {
        return EventJson.toJson(new InternalOrderDto(orderId, "ORD20261229ABCDEF", userId, status, payableCents,
                "CNY", expiresAt, null, List.of(new InternalOrderItem(UUID.randomUUID(), 2))));
    }

    @TestConfiguration
    static class CaptureConfig {

        static final BlockingQueue<EventEnvelope<JsonNode>> RECEIVED = new LinkedBlockingQueue<>();

        @Bean
        CaptureListener captureListener() {
            return new CaptureListener();
        }

        static class CaptureListener {

            @KafkaListener(topics = Topics.PAYMENT, groupId = "payment-it-capture")
            void onMessage(EventEnvelope<JsonNode> event) {
                RECEIVED.add(event);
            }
        }
    }
}
