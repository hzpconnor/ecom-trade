package com.xinxi.ecom.payment.web;

import com.xinxi.ecom.commons.security.CurrentUser;
import com.xinxi.ecom.payment.payment.PaymentDto;
import com.xinxi.ecom.payment.service.PaymentService;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/payments")
public class PaymentController {

    private final PaymentService paymentService;

    public PaymentController(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public PaymentDto create(@Valid @RequestBody CreatePaymentRequest request) {
        return paymentService.create(CurrentUser.requiredUserId(), request.orderId());
    }

    @GetMapping("/{paymentId}")
    public PaymentDto get(@PathVariable UUID paymentId) {
        return paymentService.get(paymentId, CurrentUser.requiredUserId(), CurrentUser.hasRole("admin"));
    }

    @GetMapping("/order/{orderId}")
    public List<PaymentDto> listByOrder(@PathVariable UUID orderId) {
        return paymentService.listByOrder(orderId, CurrentUser.requiredUserId(), CurrentUser.hasRole("admin"));
    }

    @PostMapping("/{paymentId}/simulate")
    public PaymentDto simulate(@PathVariable UUID paymentId, @Valid @RequestBody SimulatePaymentRequest request) {
        return paymentService.simulate(paymentId, CurrentUser.requiredUserId(), CurrentUser.hasRole("admin"),
                request.outcome(), request.reason());
    }
}
