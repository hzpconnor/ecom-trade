package com.xinxi.ecom.inventory;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.xinxi.ecom.commons.event.EventEnvelope;
import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.json.EventJson;
import com.xinxi.ecom.commons.model.Address;
import com.xinxi.ecom.commons.test.AbstractInfraIT;
import com.xinxi.ecom.commons.test.JwtTestSupport;
import com.xinxi.ecom.inventory.event.CatalogEventListener;
import com.xinxi.ecom.inventory.event.OrderEventListener;
import com.xinxi.ecom.inventory.reservation.Reservation;
import com.xinxi.ecom.inventory.reservation.ReservationRepository;
import com.xinxi.ecom.inventory.reservation.ReservationStatus;
import com.xinxi.ecom.inventory.service.InventoryService;
import com.xinxi.ecom.inventory.stock.Stock;
import com.xinxi.ecom.inventory.stock.StockRepository;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;

/**
 * inventory-service against embedded PostgreSQL and Kafka: the HTTP contract, the demo seed, the
 * reservation state machine driven by order events, the emitted inventory events and idempotency.
 */
@SpringBootTest
@AutoConfigureMockMvc
class InventoryServiceIT extends AbstractInfraIT {

    private static final UUID ADMIN_ID = UUID.fromString("55555555-5555-4555-8555-555555555555");
    private static final UUID CUSTOMER_ID = UUID.fromString("66666666-6666-4666-8666-666666666666");
    private static final List<UUID> DEMO_SKUS = List.of(
            UUID.fromString("33333333-3333-4333-8333-333333333301"),
            UUID.fromString("33333333-3333-4333-8333-333333333302"),
            UUID.fromString("33333333-3333-4333-8333-333333333303"),
            UUID.fromString("33333333-3333-4333-8333-333333333304"),
            UUID.fromString("33333333-3333-4333-8333-333333333305"));
    private static final List<Integer> DEMO_QUANTITIES = List.of(50, 30, 100, 200, 150);

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private InventoryService inventoryService;

    @Autowired
    private StockRepository stockRepository;

    @Autowired
    private ReservationRepository reservationRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private KafkaTemplate<String, String> kafkaTemplate;

    // ---- schema and demo seed ----

    @Test
    void flywayCreatesTheSchemaAndSeedsTheDemoStockIdempotently() {
        Integer tables = jdbcTemplate.queryForObject("""
                select count(*) from information_schema.tables
                where table_schema = 'public'
                  and table_name in ('stock', 'reservations', 'restock_log', 'outbox_events', 'processed_events')
                """, Integer.class);
        assertThat(tables).isEqualTo(5);

        for (int i = 0; i < DEMO_SKUS.size(); i++) {
            Stock stock = stockRepository.findById(DEMO_SKUS.get(i)).orElseThrow();
            assertThat(stock.getAvailableQty()).isEqualTo(DEMO_QUANTITIES.get(i));
            assertThat(stock.getReservedQty()).isZero();
        }

        // Re-running the seed statement never resets stock that has moved.
        jdbcTemplate.update("insert into stock (sku_id, available_qty, reserved_qty) values (?, 999, 0) "
                + "on conflict (sku_id) do nothing", DEMO_SKUS.get(0));
        assertThat(stockRepository.findById(DEMO_SKUS.get(0)).orElseThrow().getAvailableQty()).isEqualTo(50);
        assertThat(jdbcTemplate.queryForObject("select count(*) from stock where sku_id = ?", Integer.class,
                DEMO_SKUS.get(0))).isEqualTo(1);
    }

    // ---- HTTP contract ----

    @Test
    void stockIsReadableWithoutAToken() throws Exception {
        UUID skuId = newSku(7);
        mockMvc.perform(get("/api/v1/inventory/skus/{skuId}", skuId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.skuId").value(skuId.toString()))
                .andExpect(jsonPath("$.availableQty").value(7))
                .andExpect(jsonPath("$.reservedQty").value(0))
                .andExpect(jsonPath("$.inStock").value(true))
                .andExpect(jsonPath("$.updatedAt").isNotEmpty());
    }

    @Test
    void unknownStockIsNotFound() throws Exception {
        mockMvc.perform(get("/api/v1/inventory/skus/{skuId}", UUID.randomUUID()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("STOCK_NOT_FOUND"));
        mockMvc.perform(get("/api/v1/inventory/skus/not-a-uuid"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void batchReturnsTheKnownSkusInTheRequestedOrder() throws Exception {
        UUID first = newSku(3);
        UUID second = newSku(0);
        UUID unknown = UUID.randomUUID();

        mockMvc.perform(post("/api/v1/inventory/skus:batch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"skuIds\":[\"%s\",\"%s\",\"%s\"]}".formatted(first, unknown, second)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].skuId").value(first.toString()))
                .andExpect(jsonPath("$[1].skuId").value(second.toString()))
                .andExpect(jsonPath("$[1].inStock").value(false));
    }

    @Test
    void batchRejectsAnEmptyList() throws Exception {
        mockMvc.perform(post("/api/v1/inventory/skus:batch")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"skuIds\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("skuIds"));
    }

    @Test
    void adminEndpointsRequireTheAdminRole() throws Exception {
        mockMvc.perform(get("/api/v1/admin/inventory"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
        mockMvc.perform(get("/api/v1/admin/inventory").with(JwtTestSupport.customer(CUSTOMER_ID)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN"));
    }

    @Test
    void adminCanListFilterAndSetStock() throws Exception {
        String prefix = UUID.randomUUID().toString().substring(0, 8);
        UUID low = UUID.fromString(prefix + "-1111-4111-8111-111111111111");
        UUID high = UUID.fromString(prefix + "-2222-4222-8222-222222222222");
        newSku(low, 3);
        newSku(high, 50);

        mockMvc.perform(get("/api/v1/admin/inventory").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("q", prefix)
                        .param("sort", "availableQty,desc"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(0))
                .andExpect(jsonPath("$.size").value(20))
                .andExpect(jsonPath("$.totalElements").value(2))
                .andExpect(jsonPath("$.totalPages").value(1))
                .andExpect(jsonPath("$.items.length()").value(2))
                .andExpect(jsonPath("$.items[0].skuId").value(high.toString()));

        mockMvc.perform(get("/api/v1/admin/inventory").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("q", prefix)
                        .param("lowStockOnly", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].skuId").value(low.toString()));

        mockMvc.perform(put("/api/v1/admin/inventory/skus/{skuId}", low).with(JwtTestSupport.admin(ADMIN_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"availableQty\":12}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.availableQty").value(12));
        assertThat(stockRepository.findById(low).orElseThrow().getAvailableQty()).isEqualTo(12);

        mockMvc.perform(get("/api/v1/admin/inventory").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("sort", "price,asc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
        mockMvc.perform(get("/api/v1/admin/inventory").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("size", "500"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"));
    }

    @Test
    void setStockFailsForAnUnknownSkuAndRejectsANegativeQuantity() throws Exception {
        mockMvc.perform(put("/api/v1/admin/inventory/skus/{skuId}", UUID.randomUUID())
                        .with(JwtTestSupport.admin(ADMIN_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"availableQty\":5}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("STOCK_NOT_FOUND"));

        UUID skuId = newSku(4);
        mockMvc.perform(put("/api/v1/admin/inventory/skus/{skuId}", skuId).with(JwtTestSupport.admin(ADMIN_ID))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"availableQty\":-1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_ERROR"))
                .andExpect(jsonPath("$.errors[0].field").value("availableQty"));
        assertThat(stockRepository.findById(skuId).orElseThrow().getAvailableQty()).isEqualTo(4);
    }

    // ---- order events ----

    @Test
    void orderCreatedReservesAndOrderPaidCommits() throws Exception {
        UUID first = newSku(10);
        UUID second = newSku(5);
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        publish(Topics.ORDER, orderId, EventTypes.ORDER_CREATED,
                orderCreated(orderId, userId, Map.of(first, 2, second, 1)));

        Events.InventoryReserved reserved = awaitEvent(orderId, EventTypes.INVENTORY_RESERVED,
                Events.InventoryReserved.class);
        assertThat(reserved.userId()).isEqualTo(userId);
        assertThat(reserved.reservations()).containsExactlyInAnyOrder(
                new Events.Reservation(first, 2), new Events.Reservation(second, 1));
        assertThat(stock(first)).extracting(Stock::getAvailableQty, Stock::getReservedQty).containsExactly(8, 2);
        assertThat(stock(second)).extracting(Stock::getAvailableQty, Stock::getReservedQty).containsExactly(4, 1);
        assertThat(reservationRepository.findByOrderId(orderId))
                .extracting(Reservation::getStatus)
                .containsOnly(ReservationStatus.RESERVED);

        publish(Topics.ORDER, orderId, EventTypes.ORDER_PAID, orderPaid(orderId, userId));

        Events.InventoryCommitted committed = awaitEvent(orderId, EventTypes.INVENTORY_COMMITTED,
                Events.InventoryCommitted.class);
        assertThat(committed.items()).containsExactlyInAnyOrder(
                new Events.SkuQuantity(first, 2), new Events.SkuQuantity(second, 1));
        assertThat(stock(first)).extracting(Stock::getAvailableQty, Stock::getReservedQty).containsExactly(8, 0);
        assertThat(reservationRepository.findByOrderId(orderId))
                .extracting(Reservation::getStatus)
                .containsOnly(ReservationStatus.COMMITTED);
    }

    @Test
    void orderCancelledReleasesTheReservation() throws Exception {
        UUID skuId = newSku(6);
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        publish(Topics.ORDER, orderId, EventTypes.ORDER_CREATED,
                orderCreated(orderId, userId, Map.of(skuId, 4)));
        awaitEvent(orderId, EventTypes.INVENTORY_RESERVED, Events.InventoryReserved.class);
        assertThat(stock(skuId).getAvailableQty()).isEqualTo(2);

        publish(Topics.ORDER, orderId, EventTypes.ORDER_CANCELLED, orderCancelled(orderId, userId, skuId, 4));

        awaitEvent(orderId, EventTypes.INVENTORY_RELEASED, Events.InventoryReleased.class);
        assertThat(stock(skuId)).extracting(Stock::getAvailableQty, Stock::getReservedQty).containsExactly(6, 0);
        assertThat(reservationRepository.findByOrderId(orderId))
                .extracting(Reservation::getStatus)
                .containsOnly(ReservationStatus.RELEASED);
    }

    @Test
    void orderRefundedRestocksOnce() throws Exception {
        UUID skuId = newSku(9);
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        publish(Topics.ORDER, orderId, EventTypes.ORDER_CREATED,
                orderCreated(orderId, userId, Map.of(skuId, 3)));
        awaitEvent(orderId, EventTypes.INVENTORY_RESERVED, Events.InventoryReserved.class);
        publish(Topics.ORDER, orderId, EventTypes.ORDER_PAID, orderPaid(orderId, userId));
        awaitEvent(orderId, EventTypes.INVENTORY_COMMITTED, Events.InventoryCommitted.class);
        assertThat(stock(skuId).getAvailableQty()).isEqualTo(6);

        publish(Topics.ORDER, orderId, EventTypes.ORDER_REFUNDED, orderRefunded(orderId, userId, skuId, 3));

        Events.InventoryRestocked restocked = awaitEvent(orderId, EventTypes.INVENTORY_RESTOCKED,
                Events.InventoryRestocked.class);
        assertThat(restocked.items()).containsExactly(new Events.SkuQuantity(skuId, 3));
        assertThat(stock(skuId).getAvailableQty()).isEqualTo(9);
        assertThat(reservationRepository.findByOrderId(orderId))
                .extracting(Reservation::getStatus)
                .containsOnly(ReservationStatus.COMMITTED);

        // A second refund event for the same order (new event id) must not restock again.
        UUID secondEventId = publish(Topics.ORDER, orderId, EventTypes.ORDER_REFUNDED,
                orderRefunded(orderId, userId, skuId, 3));
        awaitProcessed(OrderEventListener.GROUP, secondEventId);
        assertThat(stock(skuId).getAvailableQty()).isEqualTo(9);
    }

    @Test
    void aShortageFailsTheWholeReservation() throws Exception {
        UUID enough = newSku(10);
        UUID shortSku = newSku(1);
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        publish(Topics.ORDER, orderId, EventTypes.ORDER_CREATED,
                orderCreated(orderId, userId, Map.of(enough, 2, shortSku, 2)));

        Events.InventoryReservationFailed failed = awaitEvent(orderId, EventTypes.INVENTORY_RESERVATION_FAILED,
                Events.InventoryReservationFailed.class);
        assertThat(failed.reason()).isEqualTo("INSUFFICIENT_STOCK");
        assertThat(failed.shortages()).containsExactly(new Events.Shortage(shortSku, 2, 1));
        assertThat(reservationRepository.findByOrderId(orderId)).isEmpty();
        assertThat(stock(enough)).extracting(Stock::getAvailableQty, Stock::getReservedQty).containsExactly(10, 0);
        assertThat(stock(shortSku)).extracting(Stock::getAvailableQty, Stock::getReservedQty).containsExactly(1, 0);
    }

    @Test
    void aDuplicateEventIsProcessedOnce() throws Exception {
        UUID skuId = newSku(5);
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        EventEnvelope<Object> envelope = EventEnvelope.create(EventTypes.ORDER_CREATED, orderId,
                orderCreated(orderId, userId, Map.of(skuId, 2)), null);
        String json = EventJson.toJson(envelope);

        kafkaTemplate.send(Topics.ORDER, orderId.toString(), json).get();
        kafkaTemplate.send(Topics.ORDER, orderId.toString(), json).get();

        awaitEvent(orderId, EventTypes.INVENTORY_RESERVED, Events.InventoryReserved.class);
        awaitProcessed(OrderEventListener.GROUP, envelope.eventId());
        assertThat(reservationRepository.findByOrderId(orderId)).hasSize(1);
        assertThat(stock(skuId)).extracting(Stock::getAvailableQty, Stock::getReservedQty).containsExactly(3, 2);
    }

    @Test
    void anUnknownEventTypeIsIgnored() throws Exception {
        UUID skuId = newSku(5);
        UUID orderId = UUID.randomUUID();
        UUID eventId = publish(Topics.ORDER, orderId, EventTypes.ORDER_AWAITING_PAYMENT,
                new Events.OrderAwaitingPayment(orderId, "ORD20261229ABCDEF", UUID.randomUUID(), 1000, "CNY",
                        Instant.now().plusSeconds(1800)));

        awaitProcessed(OrderEventListener.GROUP, eventId);
        assertThat(stock(skuId).getAvailableQty()).isEqualTo(5);
        assertThat(reservationRepository.findByOrderId(orderId)).isEmpty();
    }

    @Test
    void skuCreatedCreatesAnEmptyStockRowAndNeverResetsIt() throws Exception {
        UUID skuId = UUID.randomUUID();
        UUID productId = UUID.randomUUID();
        Events.SkuChanged payload = new Events.SkuChanged(skuId, productId, "SKU-NEW", Map.of("color", "black"),
                "ACTIVE", Instant.now());

        publish(Topics.CATALOG, skuId, EventTypes.SKU_CREATED, payload);
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() ->
                assertThat(stockRepository.findById(skuId)).isPresent());
        assertThat(stock(skuId).getAvailableQty()).isZero();

        inventoryService.setStock(skuId, 4);
        UUID secondEventId = publish(Topics.CATALOG, skuId, EventTypes.SKU_CREATED, payload);
        awaitProcessed(CatalogEventListener.GROUP, secondEventId);
        assertThat(stock(skuId).getAvailableQty()).isEqualTo(4);

        UUID otherProductEvent = publish(Topics.CATALOG, productId, EventTypes.PRODUCT_UPDATED,
                new Events.ProductChanged(productId, "Title", null, UUID.randomUUID(), "Category", "ACTIVE", null,
                        List.of(), Instant.now()));
        awaitProcessed(CatalogEventListener.GROUP, otherProductEvent);
        assertThat(stock(skuId).getAvailableQty()).isEqualTo(4);
    }

    @Test
    void reservationsCanBeListedByOrder() throws Exception {
        UUID skuId = newSku(8);
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        publish(Topics.ORDER, orderId, EventTypes.ORDER_CREATED,
                orderCreated(orderId, userId, Map.of(skuId, 2)));
        awaitEvent(orderId, EventTypes.INVENTORY_RESERVED, Events.InventoryReserved.class);

        mockMvc.perform(get("/api/v1/admin/inventory/reservations").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("orderId", orderId.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(1))
                .andExpect(jsonPath("$.items[0].orderId").value(orderId.toString()))
                .andExpect(jsonPath("$.items[0].skuId").value(skuId.toString()))
                .andExpect(jsonPath("$.items[0].quantity").value(2))
                .andExpect(jsonPath("$.items[0].status").value("RESERVED"))
                .andExpect(jsonPath("$.items[0].createdAt").isNotEmpty())
                .andExpect(jsonPath("$.items[0].updatedAt").isNotEmpty());

        mockMvc.perform(get("/api/v1/admin/inventory/reservations").with(JwtTestSupport.admin(ADMIN_ID))
                        .param("orderId", UUID.randomUUID().toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void aRecordThatIsNotAnEnvelopeDoesNotBlockTheConsumer() throws Exception {
        UUID skuId = newSku(5);
        UUID orderId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();

        kafkaTemplate.send(Topics.ORDER, orderId.toString(),
                orderId + ":{\"eventId\":\"" + UUID.randomUUID() + "\"}").get();
        publish(Topics.ORDER, orderId, EventTypes.ORDER_CREATED,
                orderCreated(orderId, userId, Map.of(skuId, 2)));

        awaitEvent(orderId, EventTypes.INVENTORY_RESERVED, Events.InventoryReserved.class);
        assertThat(stock(skuId)).extracting(Stock::getAvailableQty, Stock::getReservedQty).containsExactly(3, 2);
    }

    // ---- helpers ----

    private UUID newSku(int availableQty) {
        UUID skuId = UUID.randomUUID();
        return newSku(skuId, availableQty);
    }

    private UUID newSku(UUID skuId, int availableQty) {
        inventoryService.createStockRow(skuId);
        inventoryService.setStock(skuId, availableQty);
        return skuId;
    }

    private Stock stock(UUID skuId) {
        return stockRepository.findById(skuId).orElseThrow();
    }

    private UUID publish(String topic, UUID aggregateId, String eventType, Object payload) throws Exception {
        EventEnvelope<Object> envelope = EventEnvelope.create(eventType, aggregateId, payload, null);
        kafkaTemplate.send(topic, aggregateId.toString(), EventJson.toJson(envelope)).get();
        return envelope.eventId();
    }

    private void awaitProcessed(String group, UUID eventId) {
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(jdbcTemplate.queryForObject(
                "select count(*) from processed_events where consumer_group = ? and event_id = ?",
                Integer.class, group, eventId)).isEqualTo(1));
    }

    private static <T> T awaitEvent(UUID aggregateId, String eventType, Class<T> type) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        List<String> seen = new ArrayList<>();
        while (System.nanoTime() < deadline) {
            EventEnvelope<JsonNode> event = CaptureConfig.RECEIVED.poll(500, TimeUnit.MILLISECONDS);
            if (event == null) {
                continue;
            }
            if (aggregateId.equals(event.aggregateId()) && eventType.equals(event.eventType())) {
                return event.payloadAs(type);
            }
            seen.add(event.eventType() + "/" + event.aggregateId());
        }
        throw new AssertionError("No " + eventType + " event for " + aggregateId + ", saw " + seen);
    }

    private static Events.OrderCreated orderCreated(UUID orderId, UUID userId, Map<UUID, Integer> quantities) {
        List<Events.OrderItem> items = quantities.entrySet().stream()
                .map(entry -> new Events.OrderItem(entry.getKey(), UUID.randomUUID(), "Product", "SKU-CODE",
                        Map.of("color", "black"), "/media/p/abc/list.jpg", 1000, entry.getValue(), 0,
                        1000L * entry.getValue()))
                .toList();
        long total = items.stream().mapToLong(item -> item.unitPriceCents() * item.quantity()).sum();
        Address address = new Address("Recipient", "13800000000", "Province", "City", "District", "Detail", "000000");
        return new Events.OrderCreated(orderId, "ORD20261229ABCDEF", userId, items, total, 0, total, "CNY", null,
                address, Instant.now().plusSeconds(1800));
    }

    private static Events.OrderPaid orderPaid(UUID orderId, UUID userId) {
        return new Events.OrderPaid(orderId, "ORD20261229ABCDEF", userId, UUID.randomUUID(), 1000, "CNY", null,
                List.of(), null, Instant.now());
    }

    private static Events.OrderCancelled orderCancelled(UUID orderId, UUID userId, UUID skuId, int quantity) {
        Events.OrderItem item = new Events.OrderItem(skuId, UUID.randomUUID(), "Product", "SKU-CODE", Map.of(), null,
                1000, quantity, 0, 1000L * quantity);
        return new Events.OrderCancelled(orderId, "ORD20261229ABCDEF", userId, "USER_CANCELLED", null, List.of(item),
                Instant.now());
    }

    private static Events.OrderRefunded orderRefunded(UUID orderId, UUID userId, UUID skuId, int quantity) {
        Events.OrderItem item = new Events.OrderItem(skuId, UUID.randomUUID(), "Product", "SKU-CODE", Map.of(), null,
                1000, quantity, 0, 1000L * quantity);
        return new Events.OrderRefunded(orderId, "ORD20261229ABCDEF", userId, UUID.randomUUID(), UUID.randomUUID(),
                1000L * quantity, "CNY", List.of(item), Instant.now());
    }

    @TestConfiguration
    static class CaptureConfig {

        static final BlockingQueue<EventEnvelope<JsonNode>> RECEIVED = new LinkedBlockingQueue<>();

        @Bean
        CaptureListener captureListener() {
            return new CaptureListener();
        }

        static class CaptureListener {

            @KafkaListener(topics = Topics.INVENTORY, groupId = "inventory-it-capture")
            void onMessage(EventEnvelope<JsonNode> event) {
                RECEIVED.add(event);
            }
        }
    }
}
