package com.xinxi.ecom.order.service;

import com.xinxi.ecom.commons.model.Address;
import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.order.client.AddressDto;
import com.xinxi.ecom.order.client.CalculatedLineDto;
import com.xinxi.ecom.order.client.CalculationItemDto;
import com.xinxi.ecom.order.client.CalculationResultDto;
import com.xinxi.ecom.order.client.OrderGateway;
import com.xinxi.ecom.order.client.PriceDto;
import com.xinxi.ecom.order.client.SkuSummaryDto;
import com.xinxi.ecom.order.client.StockDto;
import com.xinxi.ecom.order.order.NewOrder;
import com.xinxi.ecom.order.web.CreateOrderRequest;
import com.xinxi.ecom.order.web.OrderDetailDto;
import com.xinxi.ecom.order.web.OrderItemDto;
import com.xinxi.ecom.order.web.RequestSupport;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Order creation: the five synchronous calls of ecom-contracts/domain.md, then the persistence in
 * one transaction. Nothing here runs inside a database transaction, so a slow downstream call never
 * holds a connection of the small pool.
 */
@Service
public class OrderService {

    private static final int MAX_UNITS_PER_SKU = 99;

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    private final OrderGateway gateway;
    private final OrderWriter writer;
    private final OrderQueryService queries;
    private final IdempotencyKeys idempotencyKeys;
    private final Duration ttl;

    public OrderService(OrderGateway gateway, OrderWriter writer, OrderQueryService queries,
            IdempotencyKeys idempotencyKeys, @Value("${ecom.order.ttl:30m}") Duration ttl) {
        this.gateway = gateway;
        this.writer = writer;
        this.queries = queries;
        this.idempotencyKeys = idempotencyKeys;
        this.ttl = ttl;
    }

    public OrderDetailDto create(UUID userId, String rawIdempotencyKey, CreateOrderRequest request) {
        String key = normalizeKey(rawIdempotencyKey);
        OrderDetailDto replay = replay(userId, key, request);
        if (replay != null) {
            return replay;
        }

        UUID orderId = UUID.randomUUID();
        String couponCode = normalize(request.couponCode());
        boolean couponReserved = false;
        try {
            Map<UUID, Integer> quantities = merge(request.items());
            List<SkuSummaryDto> summaries = requireSummaries(quantities.keySet());
            Map<UUID, PriceDto> prices = requirePrices(quantities.keySet());
            requireStock(quantities);
            AddressDto address = gateway.address(userId, request.addressId());
            CalculationResultDto calculation = requireCalculation(quantities, prices, couponCode);
            if (couponCode != null) {
                gateway.reserveCoupon(couponCode, orderId);
                couponReserved = true;
            }

            NewOrder newOrder = new NewOrder(orderId, userId, couponCode, normalize(request.remark()),
                    toAddress(address), toLines(quantities, summaries, prices, calculation),
                    calculation.subtotalCents(), calculation.promotionDiscountCents(),
                    calculation.couponDiscountCents(), calculation.discountTotalCents(), calculation.payableCents(),
                    calculation.currency(), Instant.now().plus(ttl));
            OrderDetailDto created = writer.persist(userId, key, newOrder);
            if (created == null) {
                // A concurrent request with the same key won the race; replay its order.
                releaseCoupon(couponCode, orderId);
                couponReserved = false;
                return replayOrFail(userId, key, request);
            }
            return created;
        } catch (RuntimeException e) {
            if (couponReserved) {
                releaseCoupon(couponCode, orderId);
            }
            throw e;
        }
    }

    // ---- steps of the creation flow ----

    private List<SkuSummaryDto> requireSummaries(Collection<UUID> skuIds) {
        Map<UUID, SkuSummaryDto> bySkuId = index(gateway.summaries(skuIds), SkuSummaryDto::skuId);
        for (UUID skuId : skuIds) {
            SkuSummaryDto summary = bySkuId.get(skuId);
            if (summary == null) {
                throw ApiException.conflict("PRODUCT_UNAVAILABLE", "SKU " + skuId + " does not exist");
            }
            if (!"ACTIVE".equals(summary.productStatus()) || !"ACTIVE".equals(summary.skuStatus())) {
                throw ApiException.conflict("PRODUCT_UNAVAILABLE", "SKU " + skuId + " is not active");
            }
        }
        return List.copyOf(bySkuId.values());
    }

    private Map<UUID, PriceDto> requirePrices(Collection<UUID> skuIds) {
        Map<UUID, PriceDto> bySkuId = index(gateway.prices(skuIds), PriceDto::skuId);
        String currency = null;
        for (UUID skuId : skuIds) {
            PriceDto price = bySkuId.get(skuId);
            if (price == null || price.priceCents() < 0) {
                throw ApiException.conflict("PRICE_UNAVAILABLE", "SKU " + skuId + " has no price");
            }
            if (currency == null) {
                currency = price.currency();
            } else if (!currency.equals(price.currency())) {
                throw ApiException.conflict("PRICE_UNAVAILABLE", "The prices of the order use more than one currency");
            }
        }
        return bySkuId;
    }

    private void requireStock(Map<UUID, Integer> quantities) {
        Map<UUID, StockDto> bySkuId = index(gateway.stocks(quantities.keySet()), StockDto::skuId);
        quantities.forEach((skuId, quantity) -> {
            StockDto stock = bySkuId.get(skuId);
            int available = stock == null ? 0 : stock.availableQty();
            if (available < quantity) {
                throw ApiException.conflict("OUT_OF_STOCK", "SKU " + skuId + " has " + available
                        + " units available, " + quantity + " were requested");
            }
        });
    }

    /**
     * promotion-service is authoritative for the totals. An answer that does not match the requested
     * lines and prices is a downstream failure, never a silently wrong order.
     */
    private CalculationResultDto requireCalculation(Map<UUID, Integer> quantities, Map<UUID, PriceDto> prices,
            String couponCode) {
        List<CalculationItemDto> items = quantities.entrySet().stream()
                .map(entry -> new CalculationItemDto(entry.getKey(), null, entry.getValue(),
                        prices.get(entry.getKey()).priceCents()))
                .toList();
        CalculationResultDto calculation = gateway.calculate(items, couponCode);
        if (calculation == null || calculation.items() == null) {
            throw inconsistentCalculation();
        }
        Map<UUID, CalculatedLineDto> lines = index(calculation.items(), CalculatedLineDto::skuId);
        long subtotal = 0;
        long linePayable = 0;
        for (Map.Entry<UUID, Integer> entry : quantities.entrySet()) {
            CalculatedLineDto line = lines.get(entry.getKey());
            long unitPrice = prices.get(entry.getKey()).priceCents();
            if (line == null || line.quantity() != entry.getValue() || line.unitPriceCents() != unitPrice) {
                throw inconsistentCalculation();
            }
            subtotal += unitPrice * entry.getValue();
            linePayable += line.linePayableCents();
        }
        boolean consistent = calculation.subtotalCents() == subtotal
                && calculation.payableCents() == linePayable
                && calculation.payableCents() >= 0
                && calculation.discountTotalCents() <= subtotal
                && calculation.discountTotalCents() == calculation.promotionDiscountCents()
                        + calculation.couponDiscountCents();
        if (!consistent) {
            throw inconsistentCalculation();
        }
        return calculation;
    }

    private static List<NewOrder.NewOrderLine> toLines(Map<UUID, Integer> quantities,
            List<SkuSummaryDto> summaries, Map<UUID, PriceDto> prices, CalculationResultDto calculation) {
        Map<UUID, SkuSummaryDto> summaryBySkuId = index(summaries, SkuSummaryDto::skuId);
        Map<UUID, CalculatedLineDto> lineBySkuId = index(calculation.items(), CalculatedLineDto::skuId);
        return quantities.entrySet().stream().map(entry -> {
            UUID skuId = entry.getKey();
            SkuSummaryDto summary = summaryBySkuId.get(skuId);
            CalculatedLineDto line = lineBySkuId.get(skuId);
            return new NewOrder.NewOrderLine(skuId, summary.productId(), summary.productTitle(), summary.skuCode(),
                    summary.specs(), summary.imageUrl(), prices.get(skuId).priceCents(), entry.getValue(),
                    line.lineDiscountCents(), line.linePayableCents());
        }).toList();
    }

    private static Address toAddress(AddressDto address) {
        return new Address(address.recipientName(), address.phone(), address.province(), address.city(),
                address.district(), address.detail(), address.postalCode());
    }

    // ---- idempotency ----

    private OrderDetailDto replay(UUID userId, String key, CreateOrderRequest request) {
        return idempotencyKeys.findOrderId(userId, key).map(orderId -> verifyReplay(key, orderId, request))
                .orElse(null);
    }

    private OrderDetailDto replayOrFail(UUID userId, String key, CreateOrderRequest request) {
        return idempotencyKeys.findOrderId(userId, key).map(orderId -> verifyReplay(key, orderId, request))
                .orElseThrow(() -> new IllegalStateException("Idempotency key " + key + " was lost"));
    }

    private OrderDetailDto verifyReplay(String key, UUID orderId, CreateOrderRequest request) {
        OrderDetailDto existing = queries.getDetail(orderId);
        if (!sameRequest(existing, request)) {
            throw ApiException.conflict("IDEMPOTENCY_KEY_CONFLICT",
                    "Idempotency-Key " + key + " was already used for a different order");
        }
        return existing;
    }

    /**
     * The idempotency_keys table has no fingerprint of the request, so the stored order is compared
     * with the new request on the fields that are kept: lines, coupon code and remark. The address id
     * is not stored and cannot be compared.
     */
    private static boolean sameRequest(OrderDetailDto existing, CreateOrderRequest request) {
        Map<UUID, Integer> requested = merge(request.items());
        Map<UUID, Integer> stored = existing.items().stream().collect(Collectors.toMap(OrderItemDto::skuId,
                OrderItemDto::quantity, Integer::sum));
        return stored.equals(requested)
                && Objects.equals(normalize(existing.couponCode()), normalize(request.couponCode()))
                && Objects.equals(normalize(existing.remark()), normalize(request.remark()));
    }

    private void releaseCoupon(String couponCode, UUID orderId) {
        if (couponCode == null) {
            return;
        }
        try {
            gateway.releaseCoupon(couponCode, orderId);
            log.info("Released the reservation of coupon {} for order {}", couponCode, orderId);
        } catch (RuntimeException e) {
            log.error("The reservation of coupon {} for order {} could not be released", couponCode, orderId, e);
        }
    }

    // ---- helpers ----

    private static Map<UUID, Integer> merge(List<CreateOrderRequest.CreateOrderItem> items) {
        Map<UUID, Integer> quantities = new LinkedHashMap<>();
        for (CreateOrderRequest.CreateOrderItem item : items) {
            int merged = quantities.merge(item.skuId(), item.quantity(), Integer::sum);
            if (merged > MAX_UNITS_PER_SKU) {
                throw RequestSupport.validation("items",
                        "SKU " + item.skuId() + " would hold more than " + MAX_UNITS_PER_SKU + " units");
            }
        }
        return quantities;
    }

    private static <T> Map<UUID, T> index(List<T> values, Function<T, UUID> skuId) {
        Map<UUID, T> bySkuId = new LinkedHashMap<>();
        if (values != null) {
            values.forEach(value -> bySkuId.putIfAbsent(skuId.apply(value), value));
        }
        return bySkuId;
    }

    private static String normalizeKey(String raw) {
        if (raw == null || raw.isBlank()) {
            throw RequestSupport.validation("Idempotency-Key", "is required");
        }
        try {
            return UUID.fromString(raw.trim()).toString();
        } catch (IllegalArgumentException e) {
            throw RequestSupport.validation("Idempotency-Key", "must be a UUID");
        }
    }

    private static String normalize(String value) {
        return (value == null || value.isBlank()) ? null : value.trim();
    }

    private static ApiException inconsistentCalculation() {
        return ApiException.serviceUnavailable("promotion-service returned an inconsistent calculation");
    }
}
