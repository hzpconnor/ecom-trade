package com.xinxi.ecom.payment.web;

import jakarta.validation.constraints.NotNull;
import java.util.UUID;

public record CreatePaymentRequest(@NotNull UUID orderId) {
}
