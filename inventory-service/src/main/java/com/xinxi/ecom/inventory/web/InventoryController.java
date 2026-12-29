package com.xinxi.ecom.inventory.web;

import com.xinxi.ecom.inventory.service.InventoryService;
import com.xinxi.ecom.inventory.stock.StockDto;
import jakarta.validation.Valid;
import java.util.List;
import java.util.UUID;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Anonymous read endpoints used by the storefront and by order-service for the stock pre-check.
 */
@RestController
@RequestMapping("/api/v1/inventory")
public class InventoryController {

    private final InventoryService inventoryService;

    public InventoryController(InventoryService inventoryService) {
        this.inventoryService = inventoryService;
    }

    @GetMapping("/skus/{skuId}")
    public StockDto getStock(@PathVariable UUID skuId) {
        return inventoryService.getStock(skuId);
    }

    @PostMapping("/skus:batch")
    public List<StockDto> getStocks(@Valid @RequestBody SkuIdsRequest request) {
        return inventoryService.getStocks(request.skuIds());
    }
}
