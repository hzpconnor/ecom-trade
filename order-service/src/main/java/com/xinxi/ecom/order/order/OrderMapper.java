package com.xinxi.ecom.order.order;

import com.xinxi.ecom.commons.event.Events;
import com.xinxi.ecom.commons.json.EventJson;
import com.xinxi.ecom.commons.model.Address;
import com.xinxi.ecom.order.web.OrderDetailDto;
import com.xinxi.ecom.order.web.OrderItemDto;
import com.xinxi.ecom.order.web.OrderStatusHistoryDto;
import com.xinxi.ecom.order.web.OrderSummaryDto;
import java.util.List;
import java.util.Map;
import tools.jackson.core.type.TypeReference;

/**
 * Converts the entities into the API DTOs and into the event payloads. The address and the SKU specs
 * are stored as JSON text and converted here.
 */
public final class OrderMapper {

    private static final TypeReference<Map<String, String>> SPECS_TYPE = new TypeReference<>() {
    };

    private OrderMapper() {
    }

    public static String addressJson(Address address) {
        return EventJson.toJson(address);
    }

    public static Address address(Order order) {
        return EventJson.fromJson(order.getShippingAddressJson(), Address.class);
    }

    public static String specsJson(Map<String, String> specs) {
        return specs == null ? null : EventJson.toJson(specs);
    }

    public static Map<String, String> specs(OrderItem item) {
        String json = item.getSpecsJson();
        return json == null ? null : EventJson.mapper().readValue(json, SPECS_TYPE);
    }

    public static OrderItemDto toDto(OrderItem item) {
        return new OrderItemDto(item.getSkuId(), item.getProductId(), item.getProductTitle(), item.getSkuCode(),
                specs(item), item.getImageUrl(), item.getUnitPriceCents(), item.getQuantity(),
                item.getLineDiscountCents(), item.getLinePayableCents());
    }

    public static Events.OrderItem toEventItem(OrderItem item) {
        return new Events.OrderItem(item.getSkuId(), item.getProductId(), item.getProductTitle(), item.getSkuCode(),
                specs(item), item.getImageUrl(), item.getUnitPriceCents(), item.getQuantity(),
                item.getLineDiscountCents(), item.getLinePayableCents());
    }

    public static List<OrderItemDto> toItemDtos(List<OrderItem> items) {
        return items.stream().map(OrderMapper::toDto).toList();
    }

    public static List<Events.OrderItem> toEventItems(List<OrderItem> items) {
        return items.stream().map(OrderMapper::toEventItem).toList();
    }

    public static OrderStatusHistoryDto toDto(OrderStatusHistory history) {
        return new OrderStatusHistoryDto(history.getFromStatus(), history.getToStatus(), history.getReason(),
                history.getCreatedAt());
    }

    public static List<OrderStatusHistoryDto> toHistoryDtos(List<OrderStatusHistory> history) {
        return history.stream().map(OrderMapper::toDto).toList();
    }

    public static OrderSummaryDto toSummary(Order order, List<OrderItemDto> items) {
        return new OrderSummaryDto(order.getId(), order.getOrderNo(), order.getUserId(), order.getStatus(), items,
                order.getItemsTotalCents(), order.getPromotionDiscountCents(), order.getCouponDiscountCents(),
                order.getDiscountTotalCents(), order.getPayableCents(), order.getCurrency(), order.getCouponCode(),
                order.getExpiresAt(), order.getCreatedAt());
    }

    public static OrderDetailDto toDetail(Order order, List<OrderItemDto> items,
            List<OrderStatusHistoryDto> statusHistory) {
        return new OrderDetailDto(order.getId(), order.getOrderNo(), order.getUserId(), order.getStatus(), items,
                order.getItemsTotalCents(), order.getPromotionDiscountCents(), order.getCouponDiscountCents(),
                order.getDiscountTotalCents(), order.getPayableCents(), order.getCurrency(), order.getCouponCode(),
                order.getExpiresAt(), order.getCreatedAt(), order.getPaymentId(), address(order), order.getRemark(),
                order.getCancelReason(), order.getPaidAt(), order.getShippedAt(), order.getCompletedAt(),
                order.getCancelledAt(), order.getRefundedAt(), order.getUpdatedAt(), statusHistory);
    }
}
