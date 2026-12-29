package com.xinxi.ecom.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;

import com.xinxi.ecom.commons.model.Address;
import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.order.client.AddressDto;
import com.xinxi.ecom.order.client.CalculatedLineDto;
import com.xinxi.ecom.order.client.CalculationResultDto;
import com.xinxi.ecom.order.client.OrderGateway;
import com.xinxi.ecom.order.client.PriceDto;
import com.xinxi.ecom.order.client.SkuSummaryDto;
import com.xinxi.ecom.order.client.StockDto;
import com.xinxi.ecom.order.client.UserCouponDto;
import com.xinxi.ecom.order.order.NewOrder;
import com.xinxi.ecom.order.order.OrderStatus;
import com.xinxi.ecom.order.web.CreateOrderRequest;
import com.xinxi.ecom.order.web.OrderDetailDto;
import com.xinxi.ecom.order.web.OrderItemDto;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class OrderServiceTest {

    private static final UUID USER_ID = UUID.randomUUID();
    private static final UUID SKU_ID = UUID.randomUUID();
    private static final UUID PRODUCT_ID = UUID.randomUUID();
    private static final UUID ADDRESS_ID = UUID.randomUUID();
    private static final UUID EXISTING_ORDER_ID = UUID.randomUUID();
    private static final String KEY = UUID.randomUUID().toString();
    private static final long UNIT_PRICE = 499900L;

    @Mock
    private OrderGateway gateway;

    @Mock
    private OrderWriter writer;

    @Mock
    private OrderQueryService queries;

    @Mock
    private IdempotencyKeys idempotencyKeys;

    private OrderService orderService;

    @BeforeEach
    void setUp() {
        orderService = new OrderService(gateway, writer, queries, idempotencyKeys, Duration.ofMinutes(30));
    }

    // ---- happy path ----

    @Test
    void createCollectsTheFiveCallsAndPersistsTheOrder() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        stubSummaries("ACTIVE", "ACTIVE");
        stubPrices();
        stubStocks(50);
        stubAddress();
        stubCalculation(calculation(2, 0, 0));
        given(writer.persist(eq(USER_ID), eq(KEY), any(NewOrder.class)))
                .willAnswer(invocation -> detailFrom(invocation.getArgument(2)));

        OrderDetailDto created = orderService.create(USER_ID, KEY, request(2, null));

        assertThat(created.status()).isEqualTo(OrderStatus.PENDING);
        assertThat(created.payableCents()).isEqualTo(UNIT_PRICE * 2);
        ArgumentCaptor<NewOrder> captor = ArgumentCaptor.forClass(NewOrder.class);
        then(writer).should().persist(eq(USER_ID), eq(KEY), captor.capture());
        NewOrder order = captor.getValue();
        assertThat(order.orderId()).isNotNull();
        assertThat(order.userId()).isEqualTo(USER_ID);
        assertThat(order.couponCode()).isNull();
        assertThat(order.itemsTotalCents()).isEqualTo(UNIT_PRICE * 2);
        assertThat(order.lines()).singleElement().satisfies(line -> {
            assertThat(line.skuId()).isEqualTo(SKU_ID);
            assertThat(line.productId()).isEqualTo(PRODUCT_ID);
            assertThat(line.productTitle()).isEqualTo("Phone X1");
            assertThat(line.skuCode()).isEqualTo("X1-BLK-256");
            assertThat(line.specs()).containsEntry("color", "black");
            assertThat(line.imageUrl()).isEqualTo("/media/p/abc/list.jpg");
            assertThat(line.unitPriceCents()).isEqualTo(UNIT_PRICE);
            assertThat(line.quantity()).isEqualTo(2);
            assertThat(line.linePayableCents()).isEqualTo(UNIT_PRICE * 2);
        });
        assertThat(order.address().recipientName()).isEqualTo("Recipient");
        assertThat(order.expiresAt()).isBetween(Instant.now().plusSeconds(1790), Instant.now().plusSeconds(1810));

        InOrder inOrder = inOrder(gateway);
        inOrder.verify(gateway).summaries(any());
        inOrder.verify(gateway).prices(any());
        inOrder.verify(gateway).stocks(any());
        inOrder.verify(gateway).address(USER_ID, ADDRESS_ID);
        inOrder.verify(gateway).calculate(any(), isNull());
        then(gateway).should(never()).reserveCoupon(any(), any());
        then(gateway).should(never()).releaseCoupon(any(), any());
    }

    @Test
    void createUsesThePromotionTotalsAndReservesTheCoupon() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        stubSummaries("ACTIVE", "ACTIVE");
        stubPrices();
        stubStocks(50);
        stubAddress();
        stubCalculation(calculation(2, 5000, 5000));
        given(gateway.reserveCoupon(eq("WELCOME50"), any())).willReturn(userCoupon());
        given(writer.persist(eq(USER_ID), eq(KEY), any(NewOrder.class)))
                .willAnswer(invocation -> detailFrom(invocation.getArgument(2)));

        OrderDetailDto created = orderService.create(USER_ID, KEY, request(2, "WELCOME50"));

        assertThat(created.couponCode()).isEqualTo("WELCOME50");
        assertThat(created.promotionDiscountCents()).isEqualTo(5000);
        assertThat(created.couponDiscountCents()).isEqualTo(5000);
        assertThat(created.discountTotalCents()).isEqualTo(10000);
        assertThat(created.payableCents()).isEqualTo(UNIT_PRICE * 2 - 10000);
        assertThat(created.items()).singleElement()
                .satisfies(item -> assertThat(item.lineDiscountCents()).isEqualTo(10000));
        then(gateway).should().calculate(any(), eq("WELCOME50"));
        then(gateway).should().reserveCoupon(eq("WELCOME50"), any());
        then(gateway).should(never()).releaseCoupon(any(), any());
    }

    @Test
    void createMergesRepeatedLinesOfOneSku() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        stubSummaries("ACTIVE", "ACTIVE");
        stubPrices();
        stubStocks(50);
        stubAddress();
        stubCalculation(calculation(5, 0, 0));
        given(writer.persist(eq(USER_ID), eq(KEY), any(NewOrder.class)))
                .willAnswer(invocation -> detailFrom(invocation.getArgument(2)));
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new CreateOrderRequest.CreateOrderItem(SKU_ID, 2),
                new CreateOrderRequest.CreateOrderItem(SKU_ID, 3)), ADDRESS_ID, null, "please hurry");

        OrderDetailDto created = orderService.create(USER_ID, KEY, request);

        assertThat(created.items()).singleElement().satisfies(item -> assertThat(item.quantity()).isEqualTo(5));
        assertThat(created.remark()).isEqualTo("please hurry");
    }

    // ---- coupon compensation ----

    @Test
    void createReleasesTheCouponWhenTheOrderCannotBePersisted() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        stubSummaries("ACTIVE", "ACTIVE");
        stubPrices();
        stubStocks(50);
        stubAddress();
        stubCalculation(calculation(2, 0, 5000));
        given(gateway.reserveCoupon(eq("WELCOME50"), any())).willReturn(userCoupon());
        given(writer.persist(eq(USER_ID), eq(KEY), any(NewOrder.class)))
                .willThrow(new IllegalStateException("database is down"));

        assertThatThrownBy(() -> orderService.create(USER_ID, KEY, request(2, "WELCOME50")))
                .isInstanceOf(IllegalStateException.class);

        then(gateway).should().releaseCoupon(eq("WELCOME50"), any());
    }

    @Test
    void createReplaysTheWinnerWhenAConcurrentRequestTookTheIdempotencyKey() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY))
                .willReturn(Optional.empty(), Optional.of(EXISTING_ORDER_ID));
        stubSummaries("ACTIVE", "ACTIVE");
        stubPrices();
        stubStocks(50);
        stubAddress();
        stubCalculation(calculation(2, 0, 5000));
        given(gateway.reserveCoupon(eq("WELCOME50"), any())).willReturn(userCoupon());
        given(writer.persist(eq(USER_ID), eq(KEY), any(NewOrder.class))).willReturn(null);
        given(queries.getDetail(EXISTING_ORDER_ID)).willReturn(detailFrom(fixture(2, "WELCOME50")));

        OrderDetailDto replayed = orderService.create(USER_ID, KEY, request(2, "WELCOME50"));

        assertThat(replayed.orderId()).isEqualTo(EXISTING_ORDER_ID);
        then(gateway).should().releaseCoupon(eq("WELCOME50"), any());
    }

    // ---- idempotency ----

    @Test
    void createReplaysTheStoredOrderForAKnownKey() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.of(EXISTING_ORDER_ID));
        given(queries.getDetail(EXISTING_ORDER_ID)).willReturn(detailFrom(fixture(2, null)));

        OrderDetailDto replayed = orderService.create(USER_ID, KEY, request(2, null));

        assertThat(replayed.orderId()).isEqualTo(EXISTING_ORDER_ID);
        then(gateway).shouldHaveNoInteractions();
        then(writer).shouldHaveNoInteractions();
    }

    @Test
    void createFailsWhenAKnownKeyIsReusedForADifferentRequest() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.of(EXISTING_ORDER_ID));
        given(queries.getDetail(EXISTING_ORDER_ID)).willReturn(detailFrom(fixture(5, null)));

        assertThatThrownBy(() -> orderService.create(USER_ID, KEY, request(2, null)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("IDEMPOTENCY_KEY_CONFLICT");
        then(gateway).shouldHaveNoInteractions();
    }

    @Test
    void createRejectsAnIdempotencyKeyThatIsNotAUuid() {
        assertThatThrownBy(() -> orderService.create(USER_ID, "not-a-uuid", request(2, null)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("VALIDATION_ERROR");
        then(idempotencyKeys).shouldHaveNoInteractions();
        then(gateway).shouldHaveNoInteractions();
    }

    // ---- business failures ----

    @Test
    void createRejectsASkuWithoutSummary() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        given(gateway.summaries(any())).willReturn(List.of());

        assertThatThrownBy(() -> orderService.create(USER_ID, KEY, request(2, null)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PRODUCT_UNAVAILABLE");
        then(gateway).should(never()).prices(any());
    }

    @Test
    void createRejectsAnInactiveSku() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        stubSummaries("ACTIVE", "DISABLED");

        assertThatThrownBy(() -> orderService.create(USER_ID, KEY, request(2, null)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PRODUCT_UNAVAILABLE");
        then(gateway).should(never()).prices(any());
    }

    @Test
    void createRejectsASkuWithoutPrice() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        stubSummaries("ACTIVE", "ACTIVE");
        given(gateway.prices(any())).willReturn(List.of());

        assertThatThrownBy(() -> orderService.create(USER_ID, KEY, request(2, null)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("PRICE_UNAVAILABLE");
        then(gateway).should(never()).stocks(any());
    }

    @Test
    void createRejectsAShortage() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        stubSummaries("ACTIVE", "ACTIVE");
        stubPrices();
        stubStocks(1);

        assertThatThrownBy(() -> orderService.create(USER_ID, KEY, request(2, null)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("OUT_OF_STOCK");
        then(gateway).should(never()).address(any(), any());
    }

    @Test
    void createRejectsAnInconsistentCalculation() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        stubSummaries("ACTIVE", "ACTIVE");
        stubPrices();
        stubStocks(50);
        stubAddress();
        CalculationResultDto calculation = calculation(2, 0, 0);
        given(gateway.calculate(any(), any())).willReturn(new CalculationResultDto(calculation.items(),
                calculation.subtotalCents(), 0, 0, 0, calculation.payableCents() - 100, "CNY", null, null));

        assertThatThrownBy(() -> orderService.create(USER_ID, KEY, request(2, null)))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("DOWNSTREAM_UNAVAILABLE");
        then(gateway).should(never()).reserveCoupon(any(), any());
        then(writer).shouldHaveNoInteractions();
    }

    @Test
    void createRejectsMoreThan99UnitsOfOneSku() {
        given(idempotencyKeys.findOrderId(USER_ID, KEY)).willReturn(Optional.empty());
        CreateOrderRequest request = new CreateOrderRequest(List.of(
                new CreateOrderRequest.CreateOrderItem(SKU_ID, 60),
                new CreateOrderRequest.CreateOrderItem(SKU_ID, 60)), ADDRESS_ID, null, null);

        assertThatThrownBy(() -> orderService.create(USER_ID, KEY, request))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("VALIDATION_ERROR");
        then(gateway).shouldHaveNoInteractions();
    }

    // ---- fixtures ----

    private void stubSummaries(String productStatus, String skuStatus) {
        given(gateway.summaries(any())).willReturn(List.of(new SkuSummaryDto(SKU_ID, PRODUCT_ID, "Phone X1",
                "X1-BLK-256", Map.of("color", "black"), "/media/p/abc/list.jpg", productStatus, skuStatus)));
    }

    private void stubPrices() {
        given(gateway.prices(any())).willReturn(List.of(new PriceDto(SKU_ID, UNIT_PRICE, "CNY", Instant.now())));
    }

    private void stubStocks(int availableQty) {
        given(gateway.stocks(any()))
                .willReturn(List.of(new StockDto(SKU_ID, availableQty, 0, availableQty > 0, Instant.now())));
    }

    private void stubAddress() {
        given(gateway.address(USER_ID, ADDRESS_ID)).willReturn(new AddressDto(ADDRESS_ID, "Recipient",
                "13800000000", "Province", "City", "District", "Detail", "000000", Instant.now()));
    }

    private void stubCalculation(CalculationResultDto calculation) {
        given(gateway.calculate(any(), any())).willReturn(calculation);
    }

    private static CalculationResultDto calculation(int quantity, long promotionDiscount, long couponDiscount) {
        long subtotal = UNIT_PRICE * quantity;
        long discount = promotionDiscount + couponDiscount;
        CalculatedLineDto line = new CalculatedLineDto(SKU_ID, quantity, UNIT_PRICE, subtotal, discount,
                subtotal - discount);
        return new CalculationResultDto(List.of(line), subtotal, promotionDiscount, couponDiscount, discount,
                subtotal - discount, "CNY", null, null);
    }

    private static UserCouponDto userCoupon() {
        return new UserCouponDto(UUID.randomUUID(), UUID.randomUUID(), "WELCOME50", "Welcome", "FIXED_OFF", 20000L,
                5000L, null, USER_ID, "RESERVED", EXISTING_ORDER_ID, Instant.now(), Instant.now(), null,
                Instant.now().plusSeconds(86400));
    }

    private static CreateOrderRequest request(int quantity, String couponCode) {
        return new CreateOrderRequest(List.of(new CreateOrderRequest.CreateOrderItem(SKU_ID, quantity)), ADDRESS_ID,
                couponCode, null);
    }

    private static NewOrder fixture(int quantity, String couponCode) {
        NewOrder.NewOrderLine line = new NewOrder.NewOrderLine(SKU_ID, PRODUCT_ID, "Phone X1", "X1-BLK-256",
                Map.of("color", "black"), "/media/p/abc/list.jpg", UNIT_PRICE, quantity, 0, UNIT_PRICE * quantity);
        Address address = new Address("Recipient", "13800000000", "Province", "City", "District", "Detail", "000000");
        return new NewOrder(EXISTING_ORDER_ID, USER_ID, couponCode, null, address, List.of(line),
                UNIT_PRICE * quantity, 0, 0, 0, UNIT_PRICE * quantity, "CNY", Instant.now().plusSeconds(1800));
    }

    private static OrderDetailDto detailFrom(NewOrder newOrder) {
        List<OrderItemDto> items = newOrder.lines().stream()
                .map(line -> new OrderItemDto(line.skuId(), line.productId(), line.productTitle(), line.skuCode(),
                        line.specs(), line.imageUrl(), line.unitPriceCents(), line.quantity(),
                        line.lineDiscountCents(), line.linePayableCents()))
                .toList();
        Instant now = Instant.now();
        return new OrderDetailDto(newOrder.orderId(), "ORD20261229ABCDEF", newOrder.userId(), OrderStatus.PENDING,
                items, newOrder.itemsTotalCents(), newOrder.promotionDiscountCents(), newOrder.couponDiscountCents(),
                newOrder.discountTotalCents(), newOrder.payableCents(), newOrder.currency(), newOrder.couponCode(),
                newOrder.expiresAt(), now, null, newOrder.address(), newOrder.remark(), null, null, null, null, null,
                null, now, List.of());
    }
}
