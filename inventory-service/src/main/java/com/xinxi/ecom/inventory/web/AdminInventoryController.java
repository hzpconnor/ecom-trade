package com.xinxi.ecom.inventory.web;

import com.xinxi.ecom.commons.web.PageResponse;
import com.xinxi.ecom.inventory.reservation.ReservationDto;
import com.xinxi.ecom.inventory.service.InventoryService;
import com.xinxi.ecom.inventory.stock.StockDto;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin/inventory")
@Validated
public class AdminInventoryController {

    private final InventoryService inventoryService;

    public AdminInventoryController(InventoryService inventoryService) {
        this.inventoryService = inventoryService;
    }

    @GetMapping
    public PageResponse<StockDto> listStock(@RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) String sort,
            @RequestParam(required = false) String q,
            @RequestParam(defaultValue = "false") boolean lowStockOnly) {
        return inventoryService.listStock(q, lowStockOnly, page, size, sort);
    }

    @PutMapping("/skus/{skuId}")
    public StockDto setStock(@PathVariable UUID skuId, @Valid @RequestBody SetStockRequest request) {
        return inventoryService.setStock(skuId, request.availableQty());
    }

    @GetMapping("/reservations")
    public PageResponse<ReservationDto> listReservations(@RequestParam(defaultValue = "0") @Min(0) int page,
            @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size,
            @RequestParam(required = false) UUID orderId) {
        return inventoryService.listReservations(orderId, page, size);
    }
}
