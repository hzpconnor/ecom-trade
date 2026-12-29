package com.xinxi.ecom.payment.web;

import com.xinxi.ecom.payment.payment.SimulationOutcome;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

public record SimulatePaymentRequest(@NotNull SimulationOutcome outcome, @Size(max = 200) String reason) {
}
