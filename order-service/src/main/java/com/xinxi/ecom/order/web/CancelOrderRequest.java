package com.xinxi.ecom.order.web;

import jakarta.validation.constraints.Size;

public record CancelOrderRequest(@Size(max = 200) String reason) {
}
