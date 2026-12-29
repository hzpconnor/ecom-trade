package com.xinxi.ecom.inventory.stock;

import java.time.Instant;
import java.util.UUID;

public record StockDto(UUID skuId, int availableQty, int reservedQty, boolean inStock, Instant updatedAt) {

    public static StockDto from(Stock stock) {
        return new StockDto(stock.getSkuId(), stock.getAvailableQty(), stock.getReservedQty(),
                stock.getAvailableQty() > 0, stock.getUpdatedAt());
    }
}
