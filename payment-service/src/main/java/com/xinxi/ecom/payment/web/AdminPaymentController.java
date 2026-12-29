package com.xinxi.ecom.payment.web;

import com.xinxi.ecom.commons.web.PageResponse;
import com.xinxi.ecom.payment.payment.PaymentDto;
import com.xinxi.ecom.payment.payment.PaymentStatus;
import com.xinxi.ecom.payment.payment.RefundDto;
import com.xinxi.ecom.payment.service.PaymentService;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin")
@Validated
public class AdminPaymentController {

    private final PaymentService paymentService;

    public AdminPaymentController(PaymentService paymentService) {
        this.paymentService = paymentService;
    }

    @GetMapping("/payments")
    public PageResponse<PaymentDto> listPayments(@RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) PaymentStatus status,
            @RequestParam(required = false) UUID orderId,
            @RequestParam(required = false) UUID userId) {
        return paymentService.listAdmin(status, orderId, userId, page, size);
    }

    @GetMapping("/refunds")
    public PageResponse<RefundDto> listRefunds(@RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) UUID orderId) {
        return paymentService.listRefunds(orderId, page, size);
    }
}
