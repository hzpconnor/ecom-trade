package com.xinxi.ecom.order.web;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record RefundOrderRequest(@NotBlank @Size(max = 200) String reason) {
}
