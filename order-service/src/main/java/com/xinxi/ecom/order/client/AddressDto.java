package com.xinxi.ecom.order.client;

import java.time.Instant;
import java.util.UUID;

/**
 * Answer of user-service GET /internal/v1/users/{userId}/addresses/{addressId}.
 */
public record AddressDto(UUID id, String recipientName, String phone, String province, String city, String district,
        String detail, String postalCode, Instant createdAt) {
}
