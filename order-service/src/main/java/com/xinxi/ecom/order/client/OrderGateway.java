package com.xinxi.ecom.order.client;

import com.xinxi.ecom.commons.web.ApiException;
import com.xinxi.ecom.commons.web.DownstreamException;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * The five synchronous calls of the order creation (ecom-contracts/domain.md), each wrapped in a
 * Resilience4j circuit breaker. Token propagation, problem+json decoding and timeouts come from
 * ecom-commons.
 */
@Service
public class OrderGateway {

    private final ProductClient productClient;
    private final PricingClient pricingClient;
    private final InventoryClient inventoryClient;
    private final UserClient userClient;
    private final PromotionClient promotionClient;

    public OrderGateway(ProductClient productClient, PricingClient pricingClient, InventoryClient inventoryClient,
            UserClient userClient, PromotionClient promotionClient) {
        this.productClient = productClient;
        this.pricingClient = pricingClient;
        this.inventoryClient = inventoryClient;
        this.userClient = userClient;
        this.promotionClient = promotionClient;
    }

    @CircuitBreaker(name = "product-service", fallbackMethod = "summariesFallback")
    public List<SkuSummaryDto> summaries(Collection<UUID> skuIds) {
        return productClient.summaries(new SkuIdsRequest(List.copyOf(skuIds)));
    }

    @CircuitBreaker(name = "pricing-service", fallbackMethod = "pricesFallback")
    public List<PriceDto> prices(Collection<UUID> skuIds) {
        return pricingClient.prices(new SkuIdsRequest(List.copyOf(skuIds)));
    }

    @CircuitBreaker(name = "inventory-service", fallbackMethod = "stocksFallback")
    public List<StockDto> stocks(Collection<UUID> skuIds) {
        return inventoryClient.stocks(new SkuIdsRequest(List.copyOf(skuIds)));
    }

    @CircuitBreaker(name = "user-service", fallbackMethod = "addressFallback")
    public AddressDto address(UUID userId, UUID addressId) {
        try {
            return userClient.address(userId, addressId);
        } catch (DownstreamException e) {
            if (e.status() == HttpStatus.NOT_FOUND) {
                throw ApiException.notFound("ADDRESS_NOT_FOUND", "Address " + addressId + " does not exist");
            }
            throw e;
        }
    }

    @CircuitBreaker(name = "promotion-service", fallbackMethod = "calculateFallback")
    public CalculationResultDto calculate(List<CalculationItemDto> items, String couponCode) {
        try {
            return promotionClient.calculate(new CalculationRequest(items, couponCode));
        } catch (DownstreamException e) {
            throw couponProblem(couponCode, e);
        }
    }

    @CircuitBreaker(name = "promotion-service", fallbackMethod = "reserveCouponFallback")
    public UserCouponDto reserveCoupon(String code, UUID orderId) {
        try {
            return promotionClient.reserve(new CouponOrderRequest(code, orderId));
        } catch (DownstreamException e) {
            throw couponProblem(code, e);
        }
    }

    @CircuitBreaker(name = "promotion-service", fallbackMethod = "releaseCouponFallback")
    public void releaseCoupon(String code, UUID orderId) {
        promotionClient.release(new CouponOrderRequest(code, orderId));
    }

    private List<SkuSummaryDto> summariesFallback(Collection<UUID> skuIds, Throwable throwable) {
        throw DownstreamCalls.map("product-service", throwable);
    }

    private List<PriceDto> pricesFallback(Collection<UUID> skuIds, Throwable throwable) {
        throw DownstreamCalls.map("pricing-service", throwable);
    }

    private List<StockDto> stocksFallback(Collection<UUID> skuIds, Throwable throwable) {
        throw DownstreamCalls.map("inventory-service", throwable);
    }

    private AddressDto addressFallback(UUID userId, UUID addressId, Throwable throwable) {
        throw DownstreamCalls.map("user-service", throwable);
    }

    private CalculationResultDto calculateFallback(List<CalculationItemDto> items, String couponCode,
            Throwable throwable) {
        throw DownstreamCalls.map("promotion-service", throwable);
    }

    private UserCouponDto reserveCouponFallback(String code, UUID orderId, Throwable throwable) {
        throw DownstreamCalls.map("promotion-service", throwable);
    }

    private void releaseCouponFallback(String code, UUID orderId, Throwable throwable) {
        throw DownstreamCalls.map("promotion-service", throwable);
    }

    /**
     * A coupon that promotion-service refuses (unknown, expired, reserved by another order, below the
     * threshold) is reported to the customer as COUPON_NOT_APPLICABLE.
     */
    private static RuntimeException couponProblem(String couponCode, DownstreamException e) {
        if (couponCode != null && e.status().is4xxClientError()) {
            return ApiException.conflict("COUPON_NOT_APPLICABLE",
                    "Coupon " + couponCode + " cannot be applied: " + e.getMessage());
        }
        return e;
    }
}
