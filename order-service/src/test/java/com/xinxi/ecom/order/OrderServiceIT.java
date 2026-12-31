package com.xinxi.ecom.order;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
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
import com.xinxi.ecom.order.client.AddressDto;
import com.xinxi.ecom.order.client.CalculatedLineDto;
import com.xinxi.ecom.order.client.CalculationResultDto;
import com.xinxi.ecom.order.client.OrderGateway;
import com.xinxi.ecom.order.client.PriceDto;
import com.xinxi.ecom.order.client.SkuSummaryDto;
import com.xinxi.ecom.order.client.StockDto;
import com.xinxi.ecom.order.client.UserCouponDto;
import com.xinxi.ecom.order.event.InventoryEventListener;
import com.xinxi.ecom.order.event.PaymentEventListener;
import com.xinxi.ecom.order.order.Order;
import com.xinxi.ecom.order.order.OrderRepository;
import com.xinxi.ecom.order.order.OrderStatus;
import com.xinxi.ecom.order.service.OrderExpiryScheduler;
import com.xinxi.ecom.order.service.OrderService;
import com.xinxi.ecom.order.support.StubServer;
import com.xinxi.ecom.order.web.CreateOrderRequest;
import com.xinxi.ecom.order.web.OrderDetailDto;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
import tools.jackson.databind.JsonNode;

/**
 * order-service against embedded PostgreSQL and Kafka. The five downstream services are replaced by
 * a loopback HTTP stub, so the real Feign clients, the circuit breaker fallbacks and the problem+json
 * error decoder are part of the test.
 */
@SpringBootTest
@AutoConfigureMockMvc
class OrderServiceIT extends AbstractInfraIT {

    private static final UUID CUSTOMER_ID = UUID.fromString("77777777-7777-4777-8777-777777777777");
    private static final UUID OTHER_CUSTOMER_ID = UUID.fromString("99999999-9999-4999-8999-999999999999");
    private static final UUID ADMIN_ID = UUID.fromString("88888888-8888-4888-8888-888888888888");
    private static final UUID SKU_ID = UUID.fromString("33333333-3333-4333-8333-333333333301");
    private static final UUID PRODUCT_ID = UUID.fromString("22222222-2222-4222-8222-222222222201");
    private static final UUID ADDRESS_ID = UUID.fromString("aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa");
    private static final long UNIT_PRICE = 499900L;

    private static final String SUMMARIES = "/api/v1/products/summaries";
    private static final String PRICES = "/api/v1/prices/skus:batch";
    private static final String STOCKS = "/api/v1/inventory/skus:batch";
    private static final String ADDRESS = "/internal/v1/users/{userId}/addresses/{addressId}";
    private static final String CALCULATE = "/api/v1/promotions/calculate";
    private static final String RESERVE = "/api/v1/promotions/coupons/reserve";
    private static final String RELEASE = "/api/v1/promotions/coupons/release";

    private static final StubServer DOWNSTREAM = new StubServer();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private OrderService orderService;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private OrderExpiryScheduler expiryScheduler;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private CircuitBreakerRegistry circuitBreakerRegistry;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    @DynamicPropertySource
    static void downstreamProperties(DynamicPropertyRegistry registry) {
        registry.add("ecom.clients.product-service.url", DOWNSTREAM::url);
        registry.add("ecom.clients.pricing-service.url", DOWNSTREAM::url);
        registry.add("ecom.clients.inventory-service.url", DOWNSTREAM::url);
        registry.add("ecom.clients.user-service.url", DOWNSTREAM::url);
        registry.add("ecom.clients.promotion-service.url", DOWNSTREAM::url);
    }

    @AfterAll
    static void stopDownstream() {
        DOWNSTREAM.close();
    }

    @BeforeEach
    void stubDownstream() {
        circuitBreakerRegistry.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(50));
        DOWNSTREAM.on("GET", ADDRESS, 200, addressJson());
        DOWNSTREAM.on("POST", CALCULATE, 200, calculationJson(2, 0, 0));
        DOWNSTREAM.on("POST", RESERVE, 200, userCouponJson());
        DOWNSTREAM.on("POST", RELEASE, 204, null);
    }

    // ---- creation: HTTP contract ----

    @Test
    void createRequiresAuthentication() throws Exception {
        mockMvc.perform(post("/api/v1/orders")
                        .header("Idempotency-Key", UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(2, null)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    void createRequiresAUuidIdempotencyKey() throws Exception {
        mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(2, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"));

        mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", "not-a-uuid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(2, null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("Idempotency-Key"));
        assertThat(DOWNSTREAM.requestCount("POST", SUMMARIES)).isZero();
    }

    @Test
    void createValidatesTheRequest() throws Exception {
        String key = UUID.randomUUID().toString();
        mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[],\"addressId\":\"" + ADDRESS_ID + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("items"));

        mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"skuId\":\"" + SKU_ID + "\",\"quantity\":0}],"
                                + "\"addressId\":\"" + ADDRESS_ID + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("items[0].quantity"));

        mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"items\":[{\"skuId\":\"" + SKU_ID + "\",\"quantity\":1}]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("addressId"));
    }

    @Test
    void createSnapshotsEverythingAndEmitsOrderCreated() throws Exception {
        Instant before = Instant.now();
        String body = mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", UUID.randomUUID())
                        .header("X-Request-Id", "order-it-correlation")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(2, null)))
                .andExpect(status().isCreated())
                .andExpect(header().string("X-Request-Id", "order-it-correlation"))
                .andExpect(jsonPath("$.orderId").isNotEmpty())
                .andExpect(jsonPath("$.orderNo").isNotEmpty())
                .andExpect(jsonPath("$.userId").value(CUSTOMER_ID.toString()))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].skuId").value(SKU_ID.toString()))
                .andExpect(jsonPath("$.items[0].productId").value(PRODUCT_ID.toString()))
                .andExpect(jsonPath("$.items[0].productTitle").value("Phone X1"))
                .andExpect(jsonPath("$.items[0].skuCode").value("X1-BLK-256"))
                .andExpect(jsonPath("$.items[0].specs.color").value("black"))
                .andExpect(jsonPath("$.items[0].imageUrl").value("/media/p/abc/list.jpg"))
                .andExpect(jsonPath("$.items[0].unitPriceCents").value(UNIT_PRICE))
                .andExpect(jsonPath("$.items[0].quantity").value(2))
                .andExpect(jsonPath("$.items[0].linePayableCents").value(UNIT_PRICE * 2))
                .andExpect(jsonPath("$.itemsTotalCents").value(UNIT_PRICE * 2))
                .andExpect(jsonPath("$.discountTotalCents").value(0))
                .andExpect(jsonPath("$.payableCents").value(UNIT_PRICE * 2))
                .andExpect(jsonPath("$.currency").value("CNY"))
                .andExpect(jsonPath("$.shippingAddress.recipientName").value("Recipient"))
                .andExpect(jsonPath("$.shippingAddress.detail").value("Detail"))
                .andExpect(jsonPath("$.statusHistory.length()").value(1))
                .andExpect(jsonPath("$.statusHistory[0].fromStatus").doesNotExist())
                .andExpect(jsonPath("$.statusHistory[0].toStatus").value("PENDING"))
                .andExpect(jsonPath("$.statusHistory[0].reason").value(EventTypes.ORDER_CREATED))
                .andReturn().getResponse().getContentAsString();
        JsonNode created = EventJson.mapper().readTree(body);
        UUID orderId = UUID.fromString(created.path("orderId").asString());
        String orderNo = created.path("orderNo").asString();
        assertThat(orderNo).matches("ORD\\d{8}[A-Z0-9]{6}");
        Instant expiresAt = Instant.parse(created.path("expiresAt").asString());
        assertThat(expiresAt).isBetween(before.plusSeconds(1790), Instant.now().plusSeconds(1810));

        // persistence: order, items, history, outbox
        assertThat(jdbcTemplate.queryForObject("select count(*) from order_items where order_id = ?", Integer.class,
                orderId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject("select count(*) from order_status_history where order_id = ?",
                Integer.class, orderId)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from outbox_events where aggregate_id = ? and event_type = 'order.created'",
                Integer.class, orderId)).isEqualTo(1);

        // the downstream calls carry the caller token and the right payloads
        StubServer.Request summaries = DOWNSTREAM.requests("POST", SUMMARIES).get(0);
        assertThat(summaries.authorization()).startsWith("Bearer ");
        assertThat(summaries.requestId()).isEqualTo("order-it-correlation");
        assertThat(summaries.body()).contains(SKU_ID.toString());
        assertThat(DOWNSTREAM.requests("POST", CALCULATE).get(0).body())
                .contains("\"unitPriceCents\":" + UNIT_PRICE)
                .contains("\"quantity\":2");
        assertThat(DOWNSTREAM.requestCount("POST", RESERVE)).isZero();

        // the published event
        Events.OrderCreated event = awaitEvent(orderId, EventTypes.ORDER_CREATED, Events.OrderCreated.class);
        assertThat(event.orderNo()).isEqualTo(orderNo);
        assertThat(event.userId()).isEqualTo(CUSTOMER_ID);
        assertThat(event.items()).singleElement().satisfies(item -> {
            assertThat(item.skuId()).isEqualTo(SKU_ID);
            assertThat(item.unitPriceCents()).isEqualTo(UNIT_PRICE);
            assertThat(item.quantity()).isEqualTo(2);
        });
        assertThat(event.shippingAddress().city()).isEqualTo("City");
        assertThat(event.payableCents()).isEqualTo(UNIT_PRICE * 2);
        assertThat(event.expiresAt()).isEqualTo(expiresAt);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbcTemplate.queryForObject(
                "select status from outbox_events where aggregate_id = ? and event_type = 'order.created'",
                String.class, orderId)).isEqualTo("SENT"));
    }

    @Test
    void createIsIdempotentForTheSameKey() throws Exception {
        String key = UUID.randomUUID().toString();
        Integer before = jdbcTemplate.queryForObject("select count(*) from orders", Integer.class);
        String first = createViaHttp(key, createBody(2, null));
        String second = createViaHttp(key, createBody(2, null));

        assertThat(EventJson.mapper().readTree(second).path("orderId").asString())
                .isEqualTo(EventJson.mapper().readTree(first).path("orderId").asString());
        assertThat(jdbcTemplate.queryForObject("select count(*) from orders", Integer.class)).isEqualTo(before + 1);
        assertThat(jdbcTemplate.queryForObject("select count(*) from idempotency_keys where user_id = ? and key = ?",
                Integer.class, CUSTOMER_ID, key)).isEqualTo(1);
        assertThat(DOWNSTREAM.requestCount("POST", SUMMARIES)).isEqualTo(1);

        mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(3, null)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_CONFLICT"));
    }

    @Test
    void createWithACouponReservesItAndReleasesItWhenTheOrderCannotBeStored() throws Exception {
        String key = UUID.randomUUID().toString();
        String body = createViaHttp(key, createBody(2, "WELCOME50"));
        JsonNode created = EventJson.mapper().readTree(body);
        UUID orderId = UUID.fromString(created.path("orderId").asString());
        assertThat(created.path("couponCode").asString()).isEqualTo("WELCOME50");
        assertThat(DOWNSTREAM.requests("POST", RESERVE)).singleElement()
                .satisfies(request -> assertThat(request.body()).contains(orderId.toString()));
        assertThat(DOWNSTREAM.requestCount("POST", RELEASE)).isZero();

        // A product title that does not fit the column makes the persistence fail after the coupon
        // was reserved; the reservation must be released again.
        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "X".repeat(300)));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(50));
        DOWNSTREAM.on("GET", ADDRESS, 200, addressJson());
        DOWNSTREAM.on("POST", CALCULATE, 200, calculationJson(2, 0, 5000));
        DOWNSTREAM.on("POST", RESERVE, 200, userCouponJson());
        DOWNSTREAM.on("POST", RELEASE, 204, null);
        String failingKey = UUID.randomUUID().toString();

        mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", failingKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(2, "WELCOME50")))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
        assertThat(DOWNSTREAM.requestCount("POST", RESERVE)).isEqualTo(1);
        assertThat(DOWNSTREAM.requests("POST", RELEASE)).singleElement()
                .satisfies(request -> assertThat(request.body()).contains("WELCOME50"));
        assertThat(jdbcTemplate.queryForObject("select count(*) from idempotency_keys where user_id = ? and key = ?",
                Integer.class, CUSTOMER_ID, failingKey)).isZero();
    }

    @Test
    void createMapsDownstreamProblemsToTheOrderErrorCodes() throws Exception {
        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, "[]");
        expectCreateProblem("PRODUCT_UNAVAILABLE", 409);
        assertThat(DOWNSTREAM.requestCount("POST", PRICES)).isZero();

        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("DISABLED", "Phone X1"));
        expectCreateProblem("PRODUCT_UNAVAILABLE", 409);

        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, "[]");
        expectCreateProblem("PRICE_UNAVAILABLE", 409);
        assertThat(DOWNSTREAM.requestCount("POST", STOCKS)).isZero();

        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(1));
        expectCreateProblem("OUT_OF_STOCK", 409);
        assertThat(DOWNSTREAM.requestCount("GET", ADDRESS)).isZero();

        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(50));
        DOWNSTREAM.onProblem("GET", ADDRESS, 404, "ADDRESS_NOT_FOUND", "no such address");
        expectCreateProblem("ADDRESS_NOT_FOUND", 404);

        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(50));
        DOWNSTREAM.on("GET", ADDRESS, 200, addressJson());
        DOWNSTREAM.on("POST", CALCULATE, 200, calculationJson(2, 0, 5000));
        DOWNSTREAM.onProblem("POST", RESERVE, 409, "COUPON_RESERVED_BY_OTHER_ORDER", "taken");
        mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(2, "WELCOME50")))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("COUPON_NOT_APPLICABLE"))
                .andExpect(jsonPath("$.detail").value(containsString("taken")));
        assertThat(DOWNSTREAM.requestCount("POST", RELEASE)).isZero();
    }

    @Test
    void createReportsADownstreamFailureAsServiceUnavailable() throws Exception {
        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(50));
        DOWNSTREAM.on("GET", ADDRESS, 200, addressJson());
        DOWNSTREAM.onProblem("POST", CALCULATE, 500, "INTERNAL_ERROR", "boom");
        expectCreateProblem("DOWNSTREAM_UNAVAILABLE", 503);

        // An I/O failure (the connection is closed without an answer) is mapped the same way.
        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.drop("POST", PRICES);
        expectCreateProblem("DOWNSTREAM_UNAVAILABLE", 503);
    }

    // ---- circuit breakers ----

    @Test
    void businessAnswersDoNotOpenTheCircuit() throws Exception {
        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(50));
        DOWNSTREAM.onProblem("GET", ADDRESS, 404, "ADDRESS_NOT_FOUND", "no such address");

        // Eight rejections in a row: five of them are enough to open a circuit with the configured
        // thresholds, so every answer has to stay the business answer of the downstream service.
        for (int i = 0; i < 8; i++) {
            expectCreateProblem("ADDRESS_NOT_FOUND", 404);
        }
        assertThat(DOWNSTREAM.requestCount("GET", ADDRESS)).isEqualTo(8);
        CircuitBreaker addressBreaker = circuitBreakerRegistry.circuitBreaker("user-service");
        assertThat(addressBreaker.getState()).isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(addressBreaker.getMetrics().getNumberOfFailedCalls()).isZero();

        // A coupon that promotion-service refuses is a business answer as well.
        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(50));
        DOWNSTREAM.on("GET", ADDRESS, 200, addressJson());
        DOWNSTREAM.onProblem("POST", CALCULATE, 409, "COUPON_NOT_APPLICABLE", "unknown coupon");
        for (int i = 0; i < 8; i++) {
            mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                            .header("Idempotency-Key", UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createBody(2, "NOPE")))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.code").value("COUPON_NOT_APPLICABLE"));
        }
        assertThat(DOWNSTREAM.requestCount("POST", CALCULATE)).isEqualTo(8);
        assertThat(circuitBreakerRegistry.circuitBreaker(OrderGateway.CALCULATE_BREAKER).getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);

        // Orders are still created.
        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(50));
        DOWNSTREAM.on("GET", ADDRESS, 200, addressJson());
        DOWNSTREAM.on("POST", CALCULATE, 200, calculationJson(2, 0, 0));
        createViaHttp(UUID.randomUUID().toString(), createBody(2, null));
    }

    @Test
    void oneFailingPromotionEndpointDoesNotOpenTheOthers() throws Exception {
        DOWNSTREAM.reset();
        DOWNSTREAM.on("POST", SUMMARIES, 200, summariesJson("ACTIVE", "Phone X1"));
        DOWNSTREAM.on("POST", PRICES, 200, pricesJson());
        DOWNSTREAM.on("POST", STOCKS, 200, stocksJson(50));
        DOWNSTREAM.on("GET", ADDRESS, 200, addressJson());
        DOWNSTREAM.on("POST", CALCULATE, 200, calculationJson(2, 0, 0));
        DOWNSTREAM.onProblem("POST", RESERVE, 500, "INTERNAL_ERROR", "boom");
        DOWNSTREAM.on("POST", RELEASE, 204, null);

        for (int i = 0; i < 5; i++) {
            mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                            .header("Idempotency-Key", UUID.randomUUID())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(createBody(2, "WELCOME50")))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("DOWNSTREAM_UNAVAILABLE"));
        }

        // Five failures open the breaker of the reservation ...
        assertThat(DOWNSTREAM.requestCount("POST", RESERVE)).isEqualTo(5);
        assertThat(circuitBreakerRegistry.circuitBreaker(OrderGateway.RESERVE_BREAKER).getState())
                .isEqualTo(CircuitBreaker.State.OPEN);
        // ... and the other endpoints of promotion-service keep a breaker of their own.
        assertThat(circuitBreakerRegistry.circuitBreaker(OrderGateway.CALCULATE_BREAKER).getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);
        assertThat(circuitBreakerRegistry.circuitBreaker(OrderGateway.RELEASE_BREAKER).getState())
                .isEqualTo(CircuitBreaker.State.CLOSED);

        // An order without a coupon only calculates and is still created.
        createViaHttp(UUID.randomUUID().toString(), createBody(2, null));
        assertThat(DOWNSTREAM.requestCount("POST", CALCULATE)).isEqualTo(6);
    }

    @Test
    void theCircuitBreakerConfigurationIgnoresBusinessAnswersAndKeepsTheThresholds() {
        CircuitBreakerConfig config = circuitBreakerRegistry.circuitBreaker("product-service")
                .getCircuitBreakerConfig();

        assertThat(config.getIgnoreExceptionPredicate().test(new DownstreamException(HttpStatus.NOT_FOUND,
                "ADDRESS_NOT_FOUND", "Not found", "no such address", "user-service"))).isTrue();
        assertThat(config.getIgnoreExceptionPredicate()
                .test(ApiException.conflict("COUPON_NOT_APPLICABLE", "coupon cannot be applied"))).isTrue();
        assertThat(config.getIgnoreExceptionPredicate().test(new DownstreamException(HttpStatus.INTERNAL_SERVER_ERROR,
                "INTERNAL_ERROR", "Boom", "boom", "promotion-service"))).isFalse();
        assertThat(config.getIgnoreExceptionPredicate().test(new IllegalStateException("boom"))).isFalse();

        assertThat(config.getFailureRateThreshold()).isEqualTo(50.0f);
        assertThat(config.getSlowCallRateThreshold()).isEqualTo(50.0f);
        assertThat(config.getSlowCallDurationThreshold()).isEqualTo(Duration.ofSeconds(3));
        assertThat(config.getSlidingWindowSize()).isEqualTo(10);
        assertThat(config.getMinimumNumberOfCalls()).isEqualTo(5);
        assertThat(config.getPermittedNumberOfCallsInHalfOpenState()).isEqualTo(3);
    }

    // ---- event driven lifecycle ----

    @Test
    void inventoryEventsMoveTheOrderToAwaitingPaymentOrCancelIt() throws Exception {
        UUID reserved = newOrder().orderId();
        publish(Topics.INVENTORY, reserved, EventTypes.INVENTORY_RESERVED,
                new Events.InventoryReserved(reserved, CUSTOMER_ID, List.of(new Events.Reservation(SKU_ID, 2)),
                        Instant.now()));
        Events.OrderAwaitingPayment awaiting = awaitEvent(reserved, EventTypes.ORDER_AWAITING_PAYMENT,
                Events.OrderAwaitingPayment.class);
        assertThat(awaiting.payableCents()).isEqualTo(UNIT_PRICE * 2);
        awaitStatus(reserved, OrderStatus.AWAITING_PAYMENT);

        UUID failed = newOrder().orderId();
        publish(Topics.INVENTORY, failed, EventTypes.INVENTORY_RESERVATION_FAILED,
                new Events.InventoryReservationFailed(failed, CUSTOMER_ID,
                        List.of(new Events.Shortage(SKU_ID, 2, 0)), "INSUFFICIENT_STOCK"));
        Events.OrderCancelled cancelled = awaitEvent(failed, EventTypes.ORDER_CANCELLED,
                Events.OrderCancelled.class);
        assertThat(cancelled.reason()).isEqualTo("OUT_OF_STOCK");
        assertThat(cancelled.items()).hasSize(1);
        Order order = orderRepository.findById(failed).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(order.getCancelReason()).isEqualTo("OUT_OF_STOCK");
    }

    @Test
    void paymentAndShipmentEventsPayShipAndCompleteTheOrder() throws Exception {
        UUID orderId = newOrder().orderId();
        UUID paymentId = UUID.randomUUID();
        awaitPayment(orderId, paymentId);

        publish(Topics.SHIPMENT, orderId, EventTypes.SHIPMENT_DISPATCHED,
                new Events.ShipmentDispatched(UUID.randomUUID(), orderId, CUSTOMER_ID, "SF", "TRACK-1",
                        Instant.now()));
        awaitStatus(orderId, OrderStatus.SHIPPED);

        publish(Topics.SHIPMENT, orderId, EventTypes.SHIPMENT_DELIVERED,
                new Events.ShipmentDelivered(UUID.randomUUID(), orderId, CUSTOMER_ID, Instant.now()));
        awaitEvent(orderId, EventTypes.ORDER_COMPLETED, Events.OrderCompleted.class);
        Order order = orderRepository.findById(orderId).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.COMPLETED);
        assertThat(order.getPaidAt()).isNotNull();
        assertThat(order.getShippedAt()).isNotNull();
        assertThat(order.getCompletedAt()).isNotNull();
    }

    @Test
    void adminRefundRequestsTheRefundAndPaymentRefundedCompletesIt() throws Exception {
        UUID orderId = newOrder().orderId();
        UUID paymentId = UUID.randomUUID();
        awaitPayment(orderId, paymentId);

        String body = mockMvc.perform(post("/api/v1/admin/orders/{orderId}/refund", orderId)
                        .with(JwtTestSupport.admin(ADMIN_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"damaged box\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("REFUNDING"))
                .andExpect(jsonPath("$.paymentId").value(paymentId.toString()))
                .andReturn().getResponse().getContentAsString();
        assertThat(EventJson.mapper().readTree(body).path("statusHistory").size()).isEqualTo(4);

        Events.OrderRefundRequested requested = awaitEvent(orderId, EventTypes.ORDER_REFUND_REQUESTED,
                Events.OrderRefundRequested.class);
        assertThat(requested.paymentId()).isEqualTo(paymentId);
        assertThat(requested.amountCents()).isEqualTo(UNIT_PRICE * 2);
        assertThat(requested.reason()).isEqualTo("damaged box");

        UUID refundId = UUID.randomUUID();
        publish(Topics.PAYMENT, orderId, EventTypes.PAYMENT_REFUNDED,
                new Events.PaymentRefunded(refundId, paymentId, orderId, CUSTOMER_ID, UNIT_PRICE * 2, "CNY",
                        "damaged box", Instant.now()));
        Events.OrderRefunded refunded = awaitEvent(orderId, EventTypes.ORDER_REFUNDED, Events.OrderRefunded.class);
        assertThat(refunded.refundId()).isEqualTo(refundId);
        assertThat(refunded.items()).hasSize(1);
        Order order = orderRepository.findById(orderId).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(order.getRefundedAt()).isNotNull();
    }

    @Test
    void aLatePaymentOfACancelledOrderIsRefunded() throws Exception {
        UUID orderId = newOrder().orderId();
        publish(Topics.INVENTORY, orderId, EventTypes.INVENTORY_RESERVED,
                new Events.InventoryReserved(orderId, CUSTOMER_ID, List.of(), Instant.now()));
        awaitStatus(orderId, OrderStatus.AWAITING_PAYMENT);
        mockMvc.perform(post("/api/v1/orders/{orderId}/cancel", orderId).with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));
        awaitEvent(orderId, EventTypes.ORDER_CANCELLED, Events.OrderCancelled.class);

        // the payment succeeded although the order was cancelled in the meantime
        UUID paymentId = UUID.randomUUID();
        publish(Topics.PAYMENT, orderId, EventTypes.PAYMENT_SUCCEEDED,
                new Events.PaymentSucceeded(paymentId, orderId, CUSTOMER_ID, UNIT_PRICE * 2, "CNY", Instant.now()));

        Events.OrderRefundRequested requested = awaitEvent(orderId, EventTypes.ORDER_REFUND_REQUESTED,
                Events.OrderRefundRequested.class);
        assertThat(requested.paymentId()).isEqualTo(paymentId);
        assertThat(requested.amountCents()).isEqualTo(UNIT_PRICE * 2);
        assertThat(requested.reason()).isEqualTo("PAYMENT_AFTER_CANCEL");
        awaitStatus(orderId, OrderStatus.REFUNDING);

        UUID refundId = UUID.randomUUID();
        publish(Topics.PAYMENT, orderId, EventTypes.PAYMENT_REFUNDED,
                new Events.PaymentRefunded(refundId, paymentId, orderId, CUSTOMER_ID, UNIT_PRICE * 2, "CNY",
                        "PAYMENT_AFTER_CANCEL", Instant.now()));
        awaitEvent(orderId, EventTypes.ORDER_REFUNDED, Events.OrderRefunded.class);
        Order order = orderRepository.findById(orderId).orElseThrow();
        assertThat(order.getStatus()).isEqualTo(OrderStatus.REFUNDED);
        assertThat(order.getRefundedAt()).isNotNull();
    }

    @Test
    void refundIsRejectedForAnUnpaidOrder() throws Exception {
        UUID orderId = newOrder().orderId();
        mockMvc.perform(post("/api/v1/admin/orders/{orderId}/refund", orderId)
                        .with(JwtTestSupport.admin(ADMIN_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"damaged box\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_REFUNDABLE"));

        mockMvc.perform(post("/api/v1/admin/orders/{orderId}/refund", orderId)
                        .with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"damaged box\"}"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(post("/api/v1/admin/orders/{orderId}/refund", orderId)
                        .with(JwtTestSupport.admin(ADMIN_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("reason"));
    }

    @Test
    void eventsThatDoNotMatchTheStatusAreIgnored() throws Exception {
        UUID orderId = newOrder().orderId();
        UUID eventId = publish(Topics.PAYMENT, orderId, EventTypes.PAYMENT_SUCCEEDED,
                new Events.PaymentSucceeded(UUID.randomUUID(), orderId, CUSTOMER_ID, UNIT_PRICE * 2, "CNY",
                        Instant.now()));

        awaitProcessed(PaymentEventListener.GROUP, eventId);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);

        // an unknown event type is acknowledged as well
        UUID unknown = publish(Topics.INVENTORY, orderId, EventTypes.INVENTORY_COMMITTED,
                new Events.InventoryCommitted(orderId, CUSTOMER_ID, List.of(), Instant.now()));
        awaitProcessed(InventoryEventListener.GROUP, unknown);
        assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);

        // an event for an unknown order does not fail
        UUID missing = UUID.randomUUID();
        UUID missingEventId = publish(Topics.INVENTORY, missing, EventTypes.INVENTORY_RESERVED,
                new Events.InventoryReserved(missing, CUSTOMER_ID, List.of(), Instant.now()));
        awaitProcessed(InventoryEventListener.GROUP, missingEventId);
    }

    @Test
    void aDuplicateEventIsProcessedOnce() throws Exception {
        UUID orderId = newOrder().orderId();
        EventEnvelope<Object> envelope = EventEnvelope.create(EventTypes.INVENTORY_RESERVED, orderId,
                new Events.InventoryReserved(orderId, CUSTOMER_ID, List.of(), Instant.now()), null);
        String json = EventJson.toJson(envelope);

        kafkaTemplate.send(Topics.INVENTORY, orderId.toString(), json).get();
        kafkaTemplate.send(Topics.INVENTORY, orderId.toString(), json).get();

        awaitEvent(orderId, EventTypes.ORDER_AWAITING_PAYMENT, Events.OrderAwaitingPayment.class);
        awaitProcessed(InventoryEventListener.GROUP, envelope.eventId());
        assertThat(jdbcTemplate.queryForObject("select count(*) from order_status_history where order_id = ?",
                Integer.class, orderId)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "select count(*) from outbox_events where aggregate_id = ? and event_type = 'order.awaiting-payment'",
                Integer.class, orderId)).isEqualTo(1);
    }

    @Test
    void aRecordThatIsNotAnEnvelopeDoesNotBlockTheConsumer() throws Exception {
        UUID orderId = newOrder().orderId();

        kafkaTemplate.send(Topics.INVENTORY, orderId.toString(),
                orderId + ":{\"eventId\":\"" + UUID.randomUUID() + "\"}").get();
        publish(Topics.INVENTORY, orderId, EventTypes.INVENTORY_RESERVED,
                new Events.InventoryReserved(orderId, CUSTOMER_ID, List.of(), Instant.now()));

        awaitEvent(orderId, EventTypes.ORDER_AWAITING_PAYMENT, Events.OrderAwaitingPayment.class);
        awaitStatus(orderId, OrderStatus.AWAITING_PAYMENT);
    }

    // ---- cancel and expiry ----

    @Test
    void customerCancelIsAllowedBeforePaymentOnly() throws Exception {
        UUID pending = newOrder().orderId();
        mockMvc.perform(post("/api/v1/orders/{orderId}/cancel", pending).with(JwtTestSupport.customer(CUSTOMER_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"changed my mind\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"))
                .andExpect(jsonPath("$.cancelReason").value("USER_CANCELLED"))
                .andExpect(jsonPath("$.cancelledAt").isNotEmpty());
        Events.OrderCancelled cancelled = awaitEvent(pending, EventTypes.ORDER_CANCELLED,
                Events.OrderCancelled.class);
        assertThat(cancelled.reason()).isEqualTo("USER_CANCELLED");

        UUID awaiting = newOrder().orderId();
        publish(Topics.INVENTORY, awaiting, EventTypes.INVENTORY_RESERVED,
                new Events.InventoryReserved(awaiting, CUSTOMER_ID, List.of(), Instant.now()));
        awaitStatus(awaiting, OrderStatus.AWAITING_PAYMENT);
        mockMvc.perform(post("/api/v1/orders/{orderId}/cancel", awaiting).with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CANCELLED"));

        UUID paid = newOrder().orderId();
        awaitPayment(paid, UUID.randomUUID());
        mockMvc.perform(post("/api/v1/orders/{orderId}/cancel", paid).with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_CANCELLABLE"));

        mockMvc.perform(post("/api/v1/orders/{orderId}/cancel", pending)
                        .with(JwtTestSupport.customer(OTHER_CUSTOMER_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
    }

    @Test
    void theExpiryTimerCancelsOverdueUnpaidOrders() throws Exception {
        UUID overdue = newOrder().orderId();
        UUID notDue = newOrder().orderId();
        UUID paid = newOrder().orderId();
        awaitPayment(paid, UUID.randomUUID());
        jdbcTemplate.update("update orders set expires_at = now() - interval '1 minute' where id in (?, ?)",
                overdue, paid);

        expiryScheduler.expireOverdueOrders();

        Events.OrderCancelled cancelled = awaitEvent(overdue, EventTypes.ORDER_CANCELLED,
                Events.OrderCancelled.class);
        assertThat(cancelled.reason()).isEqualTo("EXPIRED");
        assertThat(orderRepository.findById(overdue).orElseThrow().getCancelReason()).isEqualTo("EXPIRED");
        assertThat(orderRepository.findById(notDue).orElseThrow().getStatus()).isEqualTo(OrderStatus.PENDING);
        assertThat(orderRepository.findById(paid).orElseThrow().getStatus()).isEqualTo(OrderStatus.PAID);
    }

    // ---- reads ----

    @Test
    void customersSeeOnlyOwnOrders() throws Exception {
        UUID own = newOrder().orderId();

        mockMvc.perform(get("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").isNumber())
                .andExpect(jsonPath("$.items").isArray());
        mockMvc.perform(get("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .param("status", "PENDING"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .param("status", "NOPE"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        mockMvc.perform(get("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .param("sort", "payableCents,desc"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .param("sort", "total,desc"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(get("/api/v1/orders/{orderId}", own).with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(own.toString()))
                .andExpect(jsonPath("$.statusHistory").isArray());
        mockMvc.perform(get("/api/v1/orders/{orderId}", own).with(JwtTestSupport.customer(OTHER_CUSTOMER_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
        mockMvc.perform(get("/api/v1/orders/{orderId}", UUID.randomUUID())
                        .with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
        mockMvc.perform(get("/api/v1/orders"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void adminEndpointsListFilterAndSummarize() throws Exception {
        UUID userId = UUID.randomUUID();
        OrderDetailDto order = newOrder(userId);
        UUID paid = newOrder(userId).orderId();
        awaitPayment(paid, userId, UUID.randomUUID());

        mockMvc.perform(get("/api/v1/admin/orders"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(get("/api/v1/admin/orders").with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));

        mockMvc.perform(get("/api/v1/admin/orders").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("userId", userId.toString())
                        .param("status", "PAID"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(paid.toString()));
        mockMvc.perform(get("/api/v1/admin/orders").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("orderNo", order.orderNo()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(order.orderId().toString()))
                .andExpect(jsonPath("$.items[0].items.length()").value(1));
        mockMvc.perform(get("/api/v1/admin/orders").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("from", Instant.now().minusSeconds(600).toString())
                        .param("to", Instant.now().plusSeconds(600).toString())
                        .param("sort", "createdAt,asc"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/admin/orders").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("from", "yesterday"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));

        String summary = mockMvc.perform(get("/api/v1/admin/orders/summary").with(JwtTestSupport.admin(ADMIN_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total").isNumber())
                .andExpect(jsonPath("$.byStatus").isMap())
                .andExpect(jsonPath("$.byStatus.PENDING").isNumber())
                .andExpect(jsonPath("$.byStatus.REFUNDED").isNumber())
                .andExpect(jsonPath("$.currency").value("CNY"))
                .andReturn().getResponse().getContentAsString();
        // revenue is the sum of payableCents over PAID, SHIPPED and COMPLETED orders
        assertThat(EventJson.mapper().readTree(summary).path("revenueCents").asLong())
                .isGreaterThanOrEqualTo(UNIT_PRICE * 2);

        mockMvc.perform(get("/api/v1/admin/orders/{orderId}", order.orderId())
                        .with(JwtTestSupport.admin(ADMIN_ID)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(order.orderId().toString()));
        mockMvc.perform(get("/api/v1/admin/orders/{orderId}", UUID.randomUUID())
                        .with(JwtTestSupport.admin(ADMIN_ID)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
    }

    @Test
    void theInternalEndpointIsAnonymous() throws Exception {
        OrderDetailDto order = newOrder();

        mockMvc.perform(get("/internal/v1/orders/{orderId}", order.orderId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.orderId").value(order.orderId().toString()))
                .andExpect(jsonPath("$.orderNo").value(order.orderNo()))
                .andExpect(jsonPath("$.userId").value(CUSTOMER_ID.toString()))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.payableCents").value(UNIT_PRICE * 2))
                .andExpect(jsonPath("$.currency").value("CNY"))
                .andExpect(jsonPath("$.expiresAt").isNotEmpty())
                .andExpect(jsonPath("$.paymentId").doesNotExist())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].skuId").value(SKU_ID.toString()))
                .andExpect(jsonPath("$.items[0].quantity").value(2));

        mockMvc.perform(get("/internal/v1/orders/{orderId}", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("ORDER_NOT_FOUND"));
    }

    // ---- helpers ----

    private OrderDetailDto newOrder() {
        return newOrder(CUSTOMER_ID);
    }

    private OrderDetailDto newOrder(UUID userId) {
        CreateOrderRequest request = new CreateOrderRequest(
                List.of(new CreateOrderRequest.CreateOrderItem(SKU_ID, 2)), ADDRESS_ID, null, null);
        return orderService.create(userId, UUID.randomUUID().toString(), request);
    }

    private String createViaHttp(String key, String body) throws Exception {
        return mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();
    }

    private void expectCreateProblem(String code, int status) throws Exception {
        mockMvc.perform(post("/api/v1/orders").with(JwtTestSupport.customer(CUSTOMER_ID))
                        .header("Idempotency-Key", UUID.randomUUID())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(createBody(2, null)))
                .andExpect(status().is(status))
                .andExpect(jsonPath("$.code").value(code));
    }

    private void awaitPayment(UUID orderId, UUID paymentId) throws Exception {
        awaitPayment(orderId, CUSTOMER_ID, paymentId);
    }

    private void awaitPayment(UUID orderId, UUID userId, UUID paymentId) throws Exception {
        publish(Topics.INVENTORY, orderId, EventTypes.INVENTORY_RESERVED,
                new Events.InventoryReserved(orderId, userId, List.of(), Instant.now()));
        awaitStatus(orderId, OrderStatus.AWAITING_PAYMENT);
        publish(Topics.PAYMENT, orderId, EventTypes.PAYMENT_SUCCEEDED,
                new Events.PaymentSucceeded(paymentId, orderId, userId, UNIT_PRICE * 2, "CNY", Instant.now()));
        Events.OrderPaid paid = awaitEvent(orderId, EventTypes.ORDER_PAID, Events.OrderPaid.class);
        assertThat(paid.paymentId()).isEqualTo(paymentId);
        awaitStatus(orderId, OrderStatus.PAID);
    }

    private UUID publish(String topic, UUID aggregateId, String eventType, Object payload) throws Exception {
        EventEnvelope<Object> envelope = EventEnvelope.create(eventType, aggregateId, payload, null);
        kafkaTemplate.send(topic, aggregateId.toString(), EventJson.toJson(envelope)).get();
        return envelope.eventId();
    }

    private void awaitStatus(UUID orderId, OrderStatus status) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(orderRepository.findById(orderId).orElseThrow().getStatus()).isEqualTo(status));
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

    private static String createBody(int quantity, String couponCode) {
        String coupon = couponCode == null ? "" : ",\"couponCode\":\"" + couponCode + "\"";
        return "{\"items\":[{\"skuId\":\"%s\",\"quantity\":%d}],\"addressId\":\"%s\"%s}"
                .formatted(SKU_ID, quantity, ADDRESS_ID, coupon);
    }

    private static String summariesJson(String skuStatus, String productTitle) {
        return EventJson.toJson(List.of(new SkuSummaryDto(SKU_ID, PRODUCT_ID, productTitle, "X1-BLK-256",
                Map.of("color", "black"), "/media/p/abc/list.jpg", "ACTIVE", skuStatus)));
    }

    private static String pricesJson() {
        return EventJson.toJson(List.of(new PriceDto(SKU_ID, UNIT_PRICE, "CNY", Instant.now())));
    }

    private static String stocksJson(int availableQty) {
        return EventJson.toJson(List.of(new StockDto(SKU_ID, availableQty, 0, availableQty > 0, Instant.now())));
    }

    private static String addressJson() {
        return EventJson.toJson(new AddressDto(ADDRESS_ID, "Recipient", "13800000000", "Province", "City",
                "District", "Detail", "000000", Instant.now()));
    }

    private static String calculationJson(int quantity, long promotionDiscount, long couponDiscount) {
        long subtotal = UNIT_PRICE * quantity;
        long discount = promotionDiscount + couponDiscount;
        CalculatedLineDto line = new CalculatedLineDto(SKU_ID, quantity, UNIT_PRICE, subtotal, discount,
                subtotal - discount);
        return EventJson.toJson(new CalculationResultDto(List.of(line), subtotal, promotionDiscount,
                couponDiscount, discount, subtotal - discount, "CNY", null, null));
    }

    private static String userCouponJson() {
        return EventJson.toJson(new UserCouponDto(UUID.randomUUID(), UUID.randomUUID(), "WELCOME50", "Welcome",
                "FIXED_OFF", 20000L, 5000L, null, CUSTOMER_ID, "RESERVED", null, Instant.now(), Instant.now(), null,
                Instant.now().plusSeconds(86400)));
    }

    @TestConfiguration
    static class CaptureConfig {

        static final BlockingQueue<EventEnvelope<JsonNode>> RECEIVED = new LinkedBlockingQueue<>();

        @Bean
        CaptureListener captureListener() {
            return new CaptureListener();
        }

        static class CaptureListener {

            @KafkaListener(topics = Topics.ORDER, groupId = "order-it-capture")
            void onMessage(EventEnvelope<JsonNode> event) {
                RECEIVED.add(event);
            }
        }
    }
}
