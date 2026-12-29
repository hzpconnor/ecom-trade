package com.xinxi.ecom.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;

import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.OutboxService;
import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.inventory.reservation.Reservation;
import com.xinxi.ecom.inventory.reservation.ReservationRepository;
import com.xinxi.ecom.inventory.reservation.ReservationStatus;
import com.xinxi.ecom.inventory.stock.Stock;
import com.xinxi.ecom.inventory.stock.StockDto;
import com.xinxi.ecom.inventory.stock.StockRepository;
import com.xinxi.ecom.inventory.web.RequestSupport;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;

@ExtendWith(MockitoExtension.class)
class InventoryServiceTest {

    private static final UUID ORDER_ID = UUID.randomUUID();
    private static final UUID USER_ID = UUID.randomUUID();
    private static final Instant NOW = Instant.parse("2026-12-29T12:00:00Z");

    @Mock
    private StockRepository stockRepository;

    @Mock
    private ReservationRepository reservationRepository;

    @Mock
    private OutboxService outboxService;

    @Mock
    private JdbcTemplate jdbcTemplate;

    private InventoryService inventoryService;

    @BeforeEach
    void setUp() {
        inventoryService = new InventoryService(stockRepository, reservationRepository, outboxService, jdbcTemplate);
    }

    // ---- reserve ----

    @Test
    void reserveMovesEveryLineFromAvailableToReserved() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        Stock firstStock = stock(first, 10, 0);
        Stock secondStock = stock(second, 5, 1);
        given(reservationRepository.existsByOrderId(ORDER_ID)).willReturn(false);
        given(stockRepository.findAllForUpdate(any())).willReturn(List.of(firstStock, secondStock));

        inventoryService.reserve(ORDER_ID, USER_ID, List.of(orderItem(first, 2), orderItem(second, 1)));

        assertThat(List.of(firstStock, secondStock))
                .extracting(Stock::getAvailableQty, Stock::getReservedQty)
                .containsExactly(tuple(8, 2), tuple(4, 2));
        ArgumentCaptor<Reservation> saved = ArgumentCaptor.forClass(Reservation.class);
        then(reservationRepository).should(times(2)).save(saved.capture());
        assertThat(saved.getAllValues())
                .extracting(Reservation::getSkuId, Reservation::getQuantity, Reservation::getStatus)
                .containsExactlyInAnyOrder(
                        tuple(first, 2, ReservationStatus.RESERVED),
                        tuple(second, 1, ReservationStatus.RESERVED));
        Events.InventoryReserved payload = payload(Events.InventoryReserved.class);
        assertThat(payload.orderId()).isEqualTo(ORDER_ID);
        assertThat(payload.userId()).isEqualTo(USER_ID);
        assertThat(payload.reservations()).containsExactlyInAnyOrder(
                new Events.Reservation(first, 2), new Events.Reservation(second, 1));
    }

    @Test
    void reserveAggregatesRepeatedLinesOfOneSku() {
        UUID skuId = UUID.randomUUID();
        Stock stock = stock(skuId, 10, 0);
        given(reservationRepository.existsByOrderId(ORDER_ID)).willReturn(false);
        given(stockRepository.findAllForUpdate(any())).willReturn(List.of(stock));

        inventoryService.reserve(ORDER_ID, USER_ID, List.of(orderItem(skuId, 2), orderItem(skuId, 3)));

        assertThat(payload(Events.InventoryReserved.class).reservations())
                .containsExactly(new Events.Reservation(skuId, 5));
        assertThat(stock.getAvailableQty()).isEqualTo(5);
        assertThat(stock.getReservedQty()).isEqualTo(5);
    }

    @Test
    void reserveEmitsReservationFailedAndTouchesNothingWhenOneLineIsShort() {
        UUID enough = UUID.randomUUID();
        UUID shortSku = UUID.randomUUID();
        given(reservationRepository.existsByOrderId(ORDER_ID)).willReturn(false);
        given(stockRepository.findAllForUpdate(any()))
                .willReturn(List.of(stock(enough, 10, 0), stock(shortSku, 1, 0)));

        inventoryService.reserve(ORDER_ID, USER_ID, List.of(orderItem(enough, 2), orderItem(shortSku, 2)));

        then(reservationRepository).should(never()).save(any());
        then(stockRepository).should(never()).save(any());
        then(outboxService).should().enqueue(eq(Topics.INVENTORY), eq(EventTypes.INVENTORY_RESERVATION_FAILED),
                eq(ORDER_ID), any());
        Events.InventoryReservationFailed payload = payload(Events.InventoryReservationFailed.class);
        assertThat(payload.shortages()).containsExactly(new Events.Shortage(shortSku, 2, 1));
        assertThat(payload.reason()).isEqualTo("INSUFFICIENT_STOCK");
    }

    @Test
    void reserveTreatsAnUnknownSkuAsAZeroShortage() {
        UUID unknown = UUID.randomUUID();
        given(reservationRepository.existsByOrderId(ORDER_ID)).willReturn(false);
        given(stockRepository.findAllForUpdate(any())).willReturn(List.of());

        inventoryService.reserve(ORDER_ID, USER_ID, List.of(orderItem(unknown, 1)));

        assertThat(payload(Events.InventoryReservationFailed.class).shortages())
                .containsExactly(new Events.Shortage(unknown, 1, 0));
    }

    @Test
    void reserveIsIgnoredWhenTheOrderAlreadyHasReservations() {
        given(reservationRepository.existsByOrderId(ORDER_ID)).willReturn(true);

        inventoryService.reserve(ORDER_ID, USER_ID, List.of(orderItem(UUID.randomUUID(), 1)));

        then(stockRepository).shouldHaveNoInteractions();
        then(outboxService).shouldHaveNoInteractions();
    }

    // ---- commit, release, restock ----

    @Test
    void commitTurnsReservedReservationsIntoCommitted() {
        UUID skuId = UUID.randomUUID();
        Reservation reservation = reservation(skuId, 3, ReservationStatus.RESERVED);
        Stock stock = stock(skuId, 7, 3);
        given(reservationRepository.findByOrderIdForUpdate(ORDER_ID)).willReturn(List.of(reservation));
        given(stockRepository.findAllForUpdate(any())).willReturn(List.of(stock));

        inventoryService.commit(ORDER_ID, USER_ID);

        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.COMMITTED);
        assertThat(stock.getAvailableQty()).isEqualTo(7);
        assertThat(stock.getReservedQty()).isZero();
        Events.InventoryCommitted payload = payload(Events.InventoryCommitted.class);
        assertThat(payload.items()).containsExactly(new Events.SkuQuantity(skuId, 3));
    }

    @Test
    void commitIsIgnoredWithoutReservedReservations() {
        given(reservationRepository.findByOrderIdForUpdate(ORDER_ID))
                .willReturn(List.of(reservation(UUID.randomUUID(), 1, ReservationStatus.COMMITTED)));

        inventoryService.commit(ORDER_ID, USER_ID);

        then(stockRepository).shouldHaveNoInteractions();
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void releaseReturnsTheQuantityToAvailable() {
        UUID skuId = UUID.randomUUID();
        Reservation reservation = reservation(skuId, 3, ReservationStatus.RESERVED);
        Stock stock = stock(skuId, 7, 3);
        given(reservationRepository.findByOrderIdForUpdate(ORDER_ID)).willReturn(List.of(reservation));
        given(stockRepository.findAllForUpdate(any())).willReturn(List.of(stock));

        inventoryService.release(ORDER_ID, USER_ID);

        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.RELEASED);
        assertThat(stock.getAvailableQty()).isEqualTo(10);
        assertThat(stock.getReservedQty()).isZero();
        assertThat(payload(Events.InventoryReleased.class).items())
                .containsExactly(new Events.SkuQuantity(skuId, 3));
    }

    @Test
    void releaseIsIgnoredWhenTheOrderWasNeverReserved() {
        given(reservationRepository.findByOrderIdForUpdate(ORDER_ID)).willReturn(List.of());

        inventoryService.release(ORDER_ID, USER_ID);

        then(stockRepository).shouldHaveNoInteractions();
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void restockAddsTheCommittedQuantityBack() {
        UUID skuId = UUID.randomUUID();
        Reservation reservation = reservation(skuId, 3, ReservationStatus.COMMITTED);
        Stock stock = stock(skuId, 7, 0);
        given(reservationRepository.findByOrderIdForUpdate(ORDER_ID)).willReturn(List.of(reservation));
        given(jdbcTemplate.update(anyString(), eq(ORDER_ID))).willReturn(1);
        given(stockRepository.findAllForUpdate(any())).willReturn(List.of(stock));

        inventoryService.restock(ORDER_ID, USER_ID);

        assertThat(stock.getAvailableQty()).isEqualTo(10);
        assertThat(reservation.getStatus()).isEqualTo(ReservationStatus.COMMITTED);
        assertThat(payload(Events.InventoryRestocked.class).items())
                .containsExactly(new Events.SkuQuantity(skuId, 3));
    }

    @Test
    void restockIsIgnoredWhenTheOrderWasAlreadyRestocked() {
        UUID skuId = UUID.randomUUID();
        given(reservationRepository.findByOrderIdForUpdate(ORDER_ID))
                .willReturn(List.of(reservation(skuId, 3, ReservationStatus.COMMITTED)));
        given(jdbcTemplate.update(anyString(), eq(ORDER_ID))).willReturn(0);

        inventoryService.restock(ORDER_ID, USER_ID);

        then(stockRepository).shouldHaveNoInteractions();
        then(outboxService).shouldHaveNoInteractions();
    }

    @Test
    void restockIsIgnoredWithoutCommittedReservations() {
        given(reservationRepository.findByOrderIdForUpdate(ORDER_ID))
                .willReturn(List.of(reservation(UUID.randomUUID(), 3, ReservationStatus.RELEASED)));

        inventoryService.restock(ORDER_ID, USER_ID);

        then(jdbcTemplate).shouldHaveNoInteractions();
        then(outboxService).shouldHaveNoInteractions();
    }

    // ---- stock rows ----

    @Test
    void createStockRowInsertsOnlyWhenTheRowIsMissing() {
        UUID skuId = UUID.randomUUID();
        given(jdbcTemplate.update(anyString(), eq(skuId))).willReturn(1).willReturn(0);

        inventoryService.createStockRow(skuId);
        inventoryService.createStockRow(skuId);

        then(jdbcTemplate).should(times(2)).update(anyString(), eq(skuId));
        then(stockRepository).shouldHaveNoInteractions();
    }

    @Test
    void setStockKeepsTheReservedQuantity() {
        UUID skuId = UUID.randomUUID();
        given(stockRepository.findByIdForUpdate(skuId)).willReturn(Optional.of(stock(skuId, 7, 3)));
        given(stockRepository.save(any(Stock.class))).willAnswer(invocation -> invocation.getArgument(0));

        StockDto dto = inventoryService.setStock(skuId, 20);

        assertThat(dto.availableQty()).isEqualTo(20);
        assertThat(dto.reservedQty()).isEqualTo(3);
        assertThat(dto.inStock()).isTrue();
    }

    @Test
    void setStockFailsForAnUnknownSku() {
        UUID skuId = UUID.randomUUID();
        given(stockRepository.findByIdForUpdate(skuId)).willReturn(Optional.empty());

        assertThatThrownBy(() -> inventoryService.setStock(skuId, 1))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("STOCK_NOT_FOUND");
    }

    @Test
    void getStocksOmitsUnknownSkusAndKeepsTheRequestedOrder() {
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID unknown = UUID.randomUUID();
        given(stockRepository.findAllById(any())).willReturn(List.of(stock(second, 5, 0), stock(first, 0, 0)));

        List<StockDto> stocks = inventoryService.getStocks(List.of(first, unknown, second, first));

        assertThat(stocks).extracting(StockDto::skuId).containsExactly(first, second);
        assertThat(stocks.get(0).inStock()).isFalse();
        assertThat(stocks.get(1).inStock()).isTrue();
    }

    @Test
    void getStockFailsForAnUnknownSku() {
        UUID skuId = UUID.randomUUID();
        given(stockRepository.findById(skuId)).willReturn(Optional.empty());

        assertThatThrownBy(() -> inventoryService.getStock(skuId))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("STOCK_NOT_FOUND");
    }

    // ---- request support ----

    @Test
    void sortAcceptsKnownFieldsAndRejectsTheRest() {
        Set<String> allowed = Set.of("availableQty");

        assertThat(RequestSupport.sort("availableQty,desc", allowed, null).getOrderFor("availableQty").getDirection())
                .isEqualTo(Sort.Direction.DESC);
        assertThat(RequestSupport.sort("availableQty", allowed, null).getOrderFor("availableQty").getDirection())
                .isEqualTo(Sort.Direction.ASC);
        assertThat(RequestSupport.sort("  ", allowed, null)).isNull();
        assertThatThrownBy(() -> RequestSupport.sort("price,asc", allowed, null))
                .isInstanceOf(ApiException.class)
                .extracting(ex -> ((ApiException) ex).code())
                .isEqualTo("VALIDATION_ERROR");
        assertThatThrownBy(() -> RequestSupport.sort("availableQty,up", allowed, null))
                .isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> RequestSupport.sort("availableQty,asc,extra", allowed, null))
                .isInstanceOf(ApiException.class);
    }

    // ---- fixtures ----

    private static Stock stock(UUID skuId, int available, int reserved) {
        Stock stock = new Stock();
        stock.setSkuId(skuId);
        stock.setAvailableQty(available);
        stock.setReservedQty(reserved);
        stock.setUpdatedAt(NOW);
        return stock;
    }

    private static Reservation reservation(UUID skuId, int quantity, ReservationStatus status) {
        return new Reservation(UUID.randomUUID(), ORDER_ID, skuId, quantity, status, NOW, NOW);
    }

    private static Events.OrderItem orderItem(UUID skuId, int quantity) {
        return new Events.OrderItem(skuId, UUID.randomUUID(), "Product", "SKU", Map.of(), null, 1000, quantity, 0,
                1000L * quantity);
    }

    private <T> T payload(Class<T> type) {
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        then(outboxService).should().enqueue(eq(Topics.INVENTORY), anyString(), eq(ORDER_ID), payload.capture());
        return type.cast(payload.getValue());
    }
}
