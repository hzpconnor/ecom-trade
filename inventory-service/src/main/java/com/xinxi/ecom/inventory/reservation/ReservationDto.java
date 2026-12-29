package com.xinxi.ecom.inventory.reservation;

import java.time.Instant;
import java.util.UUID;

public record ReservationDto(UUID id, UUID orderId, UUID skuId, int quantity, ReservationStatus status,
        Instant createdAt, Instant updatedAt) {

    public static ReservationDto from(Reservation reservation) {
        return new ReservationDto(reservation.getId(), reservation.getOrderId(), reservation.getSkuId(),
                reservation.getQuantity(), reservation.getStatus(), reservation.getCreatedAt(),
                reservation.getUpdatedAt());
    }
}
