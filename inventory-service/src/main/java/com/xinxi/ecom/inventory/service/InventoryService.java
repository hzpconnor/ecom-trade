package com.xinxi.ecom.inventory.service;

import com.xinxi.ecom.commons.event.EventTypes;
import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.event.Topics;
import com.xinxi.ecom.commons.outbox.OutboxService;
import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.PageResponse;
import com.xinxi.ecom.inventory.reservation.Reservation;
import com.xinxi.ecom.inventory.reservation.ReservationDto;
import com.xinxi.ecom.inventory.reservation.ReservationRepository;
import com.xinxi.ecom.inventory.reservation.ReservationStatus;
import com.xinxi.ecom.inventory.stock.Stock;
import com.xinxi.ecom.inventory.stock.StockDto;
import com.xinxi.ecom.inventory.stock.StockRepository;
import com.xinxi.ecom.inventory.web.RequestSupport;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Stock and reservations. Every event driven change locks the reservation rows of the order and
 * then the stock rows in SKU order, so that concurrent orders cannot deadlock or oversell.
 */
@Service
public class InventoryService {

    public static final int LOW_STOCK_THRESHOLD = 5;

    private static final Logger log = LoggerFactory.getLogger(InventoryService.class);

    private static final Set<String> STOCK_SORT_FIELDS =
            Set.of("skuId", "availableQty", "reservedQty", "updatedAt");

    private static final String INSERT_RESTOCK_MARKER =
            "insert into restock_log (order_id, restocked_at) values (?, now()) on conflict (order_id) do nothing";
    private static final String INSERT_STOCK_ROW =
            "insert into stock (sku_id, available_qty, reserved_qty, updated_at, version) values (?, 0, 0, now(), 0) "
                    + "on conflict (sku_id) do nothing";

    private final StockRepository stockRepository;
    private final ReservationRepository reservationRepository;
    private final OutboxService outboxService;
    private final JdbcTemplate jdbcTemplate;

    public InventoryService(StockRepository stockRepository, ReservationRepository reservationRepository,
            OutboxService outboxService, JdbcTemplate jdbcTemplate) {
        this.stockRepository = stockRepository;
        this.reservationRepository = reservationRepository;
        this.outboxService = outboxService;
        this.jdbcTemplate = jdbcTemplate;
    }

    // ---- event driven ----

    /**
     * Reserves every line of the order or nothing and emits {@code inventory.reserved} or
     * {@code inventory.reservation-failed}.
     */
    @Transactional
    public void reserve(UUID orderId, UUID userId, List<Events.OrderItem> items) {
        if (reservationRepository.existsByOrderId(orderId)) {
            log.info("Order {} already has reservations, order.created is ignored", orderId);
            return;
        }
        Map<UUID, Integer> requested = new TreeMap<>();
        for (Events.OrderItem item : items == null ? List.<Events.OrderItem>of() : items) {
            if (item != null && item.skuId() != null) {
                requested.merge(item.skuId(), item.quantity(), Integer::sum);
            }
        }
        Map<UUID, Stock> stocks = lockStock(requested.keySet());
        List<Events.Shortage> shortages = new ArrayList<>();
        requested.forEach((skuId, quantity) -> {
            Stock stock = stocks.get(skuId);
            int available = stock == null ? 0 : stock.getAvailableQty();
            if (available < quantity) {
                shortages.add(new Events.Shortage(skuId, quantity, available));
            }
        });
        Instant now = Instant.now();
        if (!shortages.isEmpty()) {
            outboxService.enqueue(Topics.INVENTORY, EventTypes.INVENTORY_RESERVATION_FAILED, orderId,
                    new Events.InventoryReservationFailed(orderId, userId, shortages, "INSUFFICIENT_STOCK"));
            log.info("Reservation of order {} failed, {} SKUs are short", orderId, shortages.size());
            return;
        }
        List<Events.Reservation> reservations = new ArrayList<>();
        requested.forEach((skuId, quantity) -> {
            Stock stock = stocks.get(skuId);
            stock.setAvailableQty(stock.getAvailableQty() - quantity);
            stock.setReservedQty(stock.getReservedQty() + quantity);
            stock.setUpdatedAt(now);
            stockRepository.save(stock);
            reservationRepository.save(new Reservation(UUID.randomUUID(), orderId, skuId, quantity,
                    ReservationStatus.RESERVED, now, now));
            reservations.add(new Events.Reservation(skuId, quantity));
        });
        outboxService.enqueue(Topics.INVENTORY, EventTypes.INVENTORY_RESERVED, orderId,
                new Events.InventoryReserved(orderId, userId, reservations, now));
        log.info("Reserved {} SKUs for order {}", reservations.size(), orderId);
    }

    /**
     * Order paid: RESERVED -&gt; COMMITTED, the reserved quantity leaves the warehouse.
     */
    @Transactional
    public void commit(UUID orderId, UUID userId) {
        List<Reservation> reserved = reservationsWithStatus(orderId, ReservationStatus.RESERVED);
        if (reserved.isEmpty()) {
            log.info("Order {} has no RESERVED reservations, order.paid is ignored", orderId);
            return;
        }
        Map<UUID, Stock> stocks = lockStock(skuIds(reserved));
        Instant now = Instant.now();
        List<Events.SkuQuantity> items = new ArrayList<>();
        for (Reservation reservation : reserved) {
            Stock stock = requireStock(stocks, reservation.getSkuId());
            stock.setReservedQty(stock.getReservedQty() - reservation.getQuantity());
            stock.setUpdatedAt(now);
            stockRepository.save(stock);
            reservation.setStatus(ReservationStatus.COMMITTED);
            reservation.setUpdatedAt(now);
            items.add(new Events.SkuQuantity(reservation.getSkuId(), reservation.getQuantity()));
        }
        outboxService.enqueue(Topics.INVENTORY, EventTypes.INVENTORY_COMMITTED, orderId,
                new Events.InventoryCommitted(orderId, userId, items, now));
        log.info("Committed {} reservations of order {}", items.size(), orderId);
    }

    /**
     * Order cancelled before payment: RESERVED -&gt; RELEASED, the quantity becomes available again.
     */
    @Transactional
    public void release(UUID orderId, UUID userId) {
        List<Reservation> reserved = reservationsWithStatus(orderId, ReservationStatus.RESERVED);
        if (reserved.isEmpty()) {
            log.info("Order {} has no RESERVED reservations, order.cancelled is ignored", orderId);
            return;
        }
        Map<UUID, Stock> stocks = lockStock(skuIds(reserved));
        Instant now = Instant.now();
        List<Events.SkuQuantity> items = new ArrayList<>();
        for (Reservation reservation : reserved) {
            Stock stock = requireStock(stocks, reservation.getSkuId());
            stock.setAvailableQty(stock.getAvailableQty() + reservation.getQuantity());
            stock.setReservedQty(stock.getReservedQty() - reservation.getQuantity());
            stock.setUpdatedAt(now);
            stockRepository.save(stock);
            reservation.setStatus(ReservationStatus.RELEASED);
            reservation.setUpdatedAt(now);
            items.add(new Events.SkuQuantity(reservation.getSkuId(), reservation.getQuantity()));
        }
        outboxService.enqueue(Topics.INVENTORY, EventTypes.INVENTORY_RELEASED, orderId,
                new Events.InventoryReleased(orderId, userId, items, now));
        log.info("Released {} reservations of order {}", items.size(), orderId);
    }

    /**
     * Order refunded: the committed quantity becomes available again. The reservations stay
     * COMMITTED (the state machine has no COMMITTED -&gt; RELEASED transition); the restock_log row
     * makes a second order.refunded for the same order a no-op.
     */
    @Transactional
    public void restock(UUID orderId, UUID userId) {
        List<Reservation> committed = reservationsWithStatus(orderId, ReservationStatus.COMMITTED);
        if (committed.isEmpty()) {
            log.warn("Order {} has no COMMITTED reservations, order.refunded is ignored", orderId);
            return;
        }
        if (jdbcTemplate.update(INSERT_RESTOCK_MARKER, orderId) == 0) {
            log.info("Order {} was already restocked, order.refunded is ignored", orderId);
            return;
        }
        Map<UUID, Stock> stocks = lockStock(skuIds(committed));
        Instant now = Instant.now();
        List<Events.SkuQuantity> items = new ArrayList<>();
        for (Reservation reservation : committed) {
            Stock stock = requireStock(stocks, reservation.getSkuId());
            stock.setAvailableQty(stock.getAvailableQty() + reservation.getQuantity());
            stock.setUpdatedAt(now);
            stockRepository.save(stock);
            items.add(new Events.SkuQuantity(reservation.getSkuId(), reservation.getQuantity()));
        }
        outboxService.enqueue(Topics.INVENTORY, EventTypes.INVENTORY_RESTOCKED, orderId,
                new Events.InventoryRestocked(orderId, userId, items, now));
        log.info("Restocked {} SKUs of order {}", items.size(), orderId);
    }

    /**
     * A new SKU starts with an empty stock row; an existing row is never touched.
     */
    @Transactional
    public void createStockRow(UUID skuId) {
        int inserted = jdbcTemplate.update(INSERT_STOCK_ROW, skuId);
        if (inserted == 1) {
            log.info("Created the stock row of SKU {}", skuId);
        } else {
            log.debug("SKU {} already has a stock row", skuId);
        }
    }

    // ---- reads ----

    @Transactional(readOnly = true)
    public StockDto getStock(UUID skuId) {
        return stockRepository.findById(skuId).map(StockDto::from).orElseThrow(() -> stockNotFound(skuId));
    }

    /**
     * Stock of the SKUs that exist, in the requested order; unknown SKUs are omitted.
     */
    @Transactional(readOnly = true)
    public List<StockDto> getStocks(List<UUID> skuIds) {
        Map<UUID, Stock> bySkuId = stockRepository.findAllById(skuIds).stream()
                .collect(Collectors.toMap(Stock::getSkuId, Function.identity()));
        Map<UUID, StockDto> ordered = new LinkedHashMap<>();
        skuIds.stream().filter(Objects::nonNull).distinct()
                .forEach(skuId -> {
                    Stock stock = bySkuId.get(skuId);
                    if (stock != null) {
                        ordered.put(skuId, StockDto.from(stock));
                    }
                });
        return List.copyOf(ordered.values());
    }

    @Transactional(readOnly = true)
    public PageResponse<StockDto> listStock(String q, boolean lowStockOnly, int page, int size, String sort) {
        String prefix = (q == null || q.isBlank()) ? null : q.trim().toLowerCase(Locale.ROOT) + "%";
        Pageable pageable = PageRequest.of(page, size,
                RequestSupport.sort(sort, STOCK_SORT_FIELDS, Sort.by(Sort.Direction.ASC, "skuId")));
        Page<Stock> result = stockRepository.search(prefix, lowStockOnly, LOW_STOCK_THRESHOLD, pageable);
        return PageResponse.of(result.getContent().stream().map(StockDto::from).toList(), page, result.getSize(),
                result.getTotalElements());
    }

    @Transactional(readOnly = true)
    public PageResponse<ReservationDto> listReservations(UUID orderId, int page, int size) {
        Pageable pageable = PageRequest.of(page, size, Sort.by(Sort.Direction.DESC, "createdAt"));
        Page<Reservation> result = orderId == null
                ? reservationRepository.findAll(pageable)
                : reservationRepository.findByOrderId(orderId, pageable);
        return PageResponse.of(result.getContent().stream().map(ReservationDto::from).toList(), page,
                result.getSize(), result.getTotalElements());
    }

    // ---- administration ----

    /**
     * Sets the absolute available quantity; the reserved quantity is untouched.
     */
    @Transactional
    public StockDto setStock(UUID skuId, int availableQty) {
        Stock stock = stockRepository.findByIdForUpdate(skuId).orElseThrow(() -> stockNotFound(skuId));
        stock.setAvailableQty(availableQty);
        stock.setUpdatedAt(Instant.now());
        return StockDto.from(stockRepository.save(stock));
    }

    // ---- helpers ----

    private List<Reservation> reservationsWithStatus(UUID orderId, ReservationStatus status) {
        return reservationRepository.findByOrderIdForUpdate(orderId).stream()
                .filter(reservation -> reservation.getStatus() == status)
                .toList();
    }

    private static Set<UUID> skuIds(List<Reservation> reservations) {
        return reservations.stream().map(Reservation::getSkuId).collect(Collectors.toSet());
    }

    private Map<UUID, Stock> lockStock(Collection<UUID> skuIds) {
        return stockRepository.findAllForUpdate(skuIds).stream()
                .collect(Collectors.toMap(Stock::getSkuId, Function.identity()));
    }

    private static Stock requireStock(Map<UUID, Stock> stocks, UUID skuId) {
        Stock stock = stocks.get(skuId);
        if (stock == null) {
            throw new IllegalStateException("Stock row of SKU " + skuId + " is missing");
        }
        return stock;
    }

    private static ApiException stockNotFound(UUID skuId) {
        return ApiException.notFound("STOCK_NOT_FOUND", "SKU " + skuId + " has no stock row");
    }
}
